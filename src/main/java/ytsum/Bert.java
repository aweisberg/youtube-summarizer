/*
 * Copyright 2026 Ariel Weisberg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ytsum;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;
import org.apache.lucene.util.VectorUtil;
import tools.jackson.databind.JsonNode;

/**
 * A published BERT text encoder, run here in Java: the model's own weights and the arithmetic its
 * makers define, with nothing but Lucene's dot product underneath. The text's vector is the encoder's
 * last answer for the opening mark, scaled to length one, which is how the models this is used with
 * (BAAI's bge and Snowflake's arctic-embed families) are meant to be read.
 *
 * <p>The model is a folder holding {@code config.json}, {@code vocab.txt} and {@code model.safetensors},
 * as its makers publish them. A safetensors file is plain numbers behind a JSON list of where each
 * array lies; reading it runs no code of the file's.
 *
 * <p>Nearly all of a model is the weights of its linear steps and its vocabulary, and they decide how
 * much memory the program needs. They are kept at half precision, 16 bits a number, and widened a row
 * at a time as they are used, so the arithmetic is still done at full precision. The vectors that come
 * out differ from the full-precision model's in the fifth decimal place.
 */
public final class Bert implements Embedder {
    private static final int ROWS_A_TASK = 32;

    /** {@code weight} holds 16-bit floats, a row for each number that comes out. */
    private record Linear(short[][] weight, float[] bias) {
        /** The step applied to each of {@code x}. The rows do not depend on one another, so the processors share them out. */
        float[][] apply(float[][] x) {
            float[][] y = new float[x.length][bias.length];
            IntStream.range(0, (bias.length + ROWS_A_TASK - 1) / ROWS_A_TASK).parallel().forEach(task -> {
                float[] row = new float[weight[0].length];
                for (int r = task * ROWS_A_TASK; r < Math.min(bias.length, (task + 1) * ROWS_A_TASK); r++) {
                    widen(weight[r], row);
                    for (int i = 0; i < x.length; i++) {
                        y[i][r] = VectorUtil.dotProduct(row, x[i]) + bias[r];
                    }
                }
            });
            return y;
        }
    }

    private static void widen(short[] halves, float[] into) {
        for (int d = 0; d < into.length; d++) {
            into[d] = Float.float16ToFloat(halves[d]);
        }
    }

    /** Layer normalization: the values are moved to mean zero and spread one, then scaled and shifted. */
    private record Norm(float[] gain, float[] shift, float epsilon) {
        float[] apply(float[] x) {
            double mean = 0;
            for (float v : x) {
                mean += v;
            }
            mean /= x.length;
            double spread = 0;
            for (float v : x) {
                spread += (v - mean) * (v - mean);
            }
            double scale = 1 / Math.sqrt(spread / x.length + epsilon);
            for (int i = 0; i < x.length; i++) {
                x[i] = (float) ((x[i] - mean) * scale) * gain[i] + shift[i];
            }
            return x;
        }
    }

    private record Layer(Linear query, Linear key, Linear value, Linear attended, Norm attentionNorm,
            Linear wide, Linear narrow, Norm outputNorm) {}

    private final String name;
    private final String queryPrefix;
    private final float least;
    private final WordPiece words;
    private final int heads;
    private final short[][] word;
    private final float[][] position;
    private final float[] kind;
    private final Norm norm;
    private final Layer[] layers;

    private Bert(String name, String queryPrefix, float least, WordPiece words, int heads, short[][] word,
            float[][] position, float[] kind, Norm norm, Layer[] layers) {
        this.name = name;
        this.queryPrefix = queryPrefix;
        this.least = least;
        this.words = words;
        this.heads = heads;
        this.word = word;
        this.position = position;
        this.kind = kind;
        this.norm = norm;
        this.layers = layers;
    }

    /** {@code queryPrefix} is what the model's makers say to put before a query, or empty. */
    public static Bert load(Path dir, String queryPrefix, float least) {
        try (FileChannel file = FileChannel.open(dir.resolve("model.safetensors"))) {
            JsonNode config = Json.MAPPER.readTree(dir.resolve("config.json").toFile());
            if (!config.path("model_type").asString("").equals("bert")
                    || !config.path("hidden_act").asString("").equals("gelu")
                    || !config.path("position_embedding_type").asString("absolute").equals("absolute")) {
                throw new IllegalArgumentException(dir + " is not a plain BERT model");
            }
            int hidden = config.path("hidden_size").asInt();
            int wide = config.path("intermediate_size").asInt();
            float epsilon = (float) config.path("layer_norm_eps").asDouble(1e-12);
            Tensors t = Tensors.open(file);
            Layer[] layers = new Layer[config.path("num_hidden_layers").asInt()];
            for (int i = 0; i < layers.length; i++) {
                String at = "encoder.layer." + i + ".";
                layers[i] = new Layer(
                        t.linear(at + "attention.self.query", hidden, hidden),
                        t.linear(at + "attention.self.key", hidden, hidden),
                        t.linear(at + "attention.self.value", hidden, hidden),
                        t.linear(at + "attention.output.dense", hidden, hidden),
                        t.norm(at + "attention.output.LayerNorm", hidden, epsilon),
                        t.linear(at + "intermediate.dense", wide, hidden),
                        t.linear(at + "output.dense", hidden, wide),
                        t.norm(at + "output.LayerNorm", hidden, epsilon));
            }
            return new Bert(dir.getFileName().toString(), queryPrefix, least, WordPiece.load(dir.resolve("vocab.txt")),
                    config.path("num_attention_heads").asInt(),
                    t.halves("embeddings.word_embeddings.weight", config.path("vocab_size").asInt(), hidden),
                    t.matrix("embeddings.position_embeddings.weight", config.path("max_position_embeddings").asInt(), hidden),
                    t.matrix("embeddings.token_type_embeddings.weight", config.path("type_vocab_size").asInt(), hidden)[0],
                    t.norm("embeddings.LayerNorm", hidden, epsilon), layers);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public float least() {
        return least;
    }

    @Override
    public float[] passage(String text) {
        return encode(words.ids(text, position.length));
    }

    @Override
    public float[] query(String text) {
        return encode(words.ids(queryPrefix + text, position.length));
    }

    /** The pieces a text is read as, for the tests. */
    int[] pieces(String text) {
        return words.ids(text, position.length);
    }

    private float[] encode(int[] ids) {
        int n = ids.length;
        int size = kind.length;
        float[][] x = new float[n][];
        for (int i = 0; i < n; i++) {
            float[] sum = new float[size];
            widen(word[ids[i]], sum);
            for (int d = 0; d < size; d++) {
                sum[d] += position[i][d] + kind[d];
            }
            x[i] = norm.apply(sum);
        }
        for (Layer layer : layers) {
            x = through(layer, x);
        }
        float[] out = x[0];
        float length = (float) Math.sqrt(VectorUtil.dotProduct(out, out));
        for (int d = 0; d < size; d++) {
            out[d] /= length;
        }
        return out;
    }

    /**
     * One layer. Each piece first gathers from all the pieces, weighted by how well its query fits their
     * keys, separately in each of the heads the vector is divided into; then it is worked on alone.
     */
    private float[][] through(Layer layer, float[][] x) {
        int n = x.length;
        int size = kind.length;
        int width = size / heads;
        float scale = (float) (1 / Math.sqrt(width));
        float[][] q = layer.query.apply(x);
        float[][] k = layer.key.apply(x);
        float[][] v = layer.value.apply(x);
        float[][] gathered = new float[n][size];
        each(n, i -> {
            float[] weight = new float[n];
            for (int from = 0; from < size; from += width) {
                float most = Float.NEGATIVE_INFINITY;
                for (int j = 0; j < n; j++) {
                    float fit = 0;
                    for (int d = from; d < from + width; d++) {
                        fit += q[i][d] * k[j][d];
                    }
                    weight[j] = fit * scale;
                    most = Math.max(most, weight[j]);
                }
                float total = 0;
                for (int j = 0; j < n; j++) {
                    weight[j] = (float) Math.exp(weight[j] - most);
                    total += weight[j];
                }
                for (int j = 0; j < n; j++) {
                    float share = weight[j] / total;
                    for (int d = from; d < from + width; d++) {
                        gathered[i][d] += share * v[j][d];
                    }
                }
            }
        });
        float[][] a = layer.attended.apply(gathered);
        each(n, i -> layer.attentionNorm.apply(plus(a[i], x[i])));
        float[][] h = layer.wide.apply(a);
        each(n, i -> {
            for (int d = 0; d < h[i].length; d++) {
                h[i][d] = gelu(h[i][d]);
            }
        });
        float[][] out = layer.narrow.apply(h);
        each(n, i -> layer.outputNorm.apply(plus(out[i], a[i])));
        return out;
    }

    /** The pieces do not depend on one another within a step, so the processors share them out. */
    private static void each(int n, IntConsumer step) {
        IntStream.range(0, n).parallel().forEach(step);
    }

    private static float[] plus(float[] into, float[] other) {
        for (int d = 0; d < into.length; d++) {
            into[d] += other[d];
        }
        return into;
    }

    private static float gelu(float x) {
        return (float) (0.5 * x * (1 + erf(x / Math.sqrt(2))));
    }

    /** Abramowitz and Stegun's formula 7.1.26, right to within 1.5e-7. Java has no error function of its own. */
    private static double erf(double x) {
        double t = 1 / (1 + 0.3275911 * Math.abs(x));
        double y = 1 - ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592)
                * t * Math.exp(-x * x);
        return x >= 0 ? y : -y;
    }

    /** The arrays of a safetensors file: eight bytes giving the length of a JSON index, the index, then the numbers. */
    private record Tensors(FileChannel file, JsonNode index, long base) {
        static Tensors open(FileChannel file) throws IOException {
            long length = read(file, 0, 8).getLong();
            if (length <= 0 || length > 100_000_000) {
                throw new IOException("not a safetensors file");
            }
            ByteBuffer json = read(file, 8, (int) length);
            return new Tensors(file, Json.MAPPER.readTree(json.array()), 8 + length);
        }

        private static ByteBuffer read(FileChannel file, long from, int length) throws IOException {
            ByteBuffer bytes = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
            while (bytes.hasRemaining()) {
                if (file.read(bytes, from + bytes.position()) < 0) {
                    throw new IOException("the model file ends early");
                }
            }
            return bytes.flip();
        }

        /** An array of the file at half precision. */
        short[][] halves(String name, int rows, int columns) throws IOException {
            long from = start(name, rows, columns);
            short[][] out = new short[rows][columns];
            for (int r = 0; r < rows; r++) {
                FloatBuffer row = read(file, from + (long) r * columns * Float.BYTES, columns * Float.BYTES).asFloatBuffer();
                for (int c = 0; c < columns; c++) {
                    out[r][c] = Float.floatToFloat16(row.get(c));
                }
            }
            return out;
        }

        float[][] matrix(String name, int rows, int columns) throws IOException {
            long from = start(name, rows, columns);
            float[][] out = new float[rows][columns];
            for (int r = 0; r < rows; r++) {
                read(file, from + (long) r * columns * Float.BYTES, columns * Float.BYTES).asFloatBuffer().get(out[r]);
            }
            return out;
        }

        /** Where in the file an array starts, once it is sure to be the numbers expected. */
        private long start(String name, int rows, int columns) throws IOException {
            JsonNode entry = index.path(name);
            JsonNode shape = entry.path("shape");
            long count = 1;
            for (JsonNode side : shape) {
                count *= side.asLong();
            }
            if (!entry.path("dtype").asString("").equals("F32") || count != (long) rows * columns) {
                throw new IOException("the model's " + name + " is not " + rows + " by " + columns + " 32-bit numbers");
            }
            return base + entry.path("data_offsets").path(0).asLong();
        }

        float[] vector(String name, int length) throws IOException {
            return matrix(name, 1, length)[0];
        }

        Linear linear(String name, int out, int in) throws IOException {
            return new Linear(halves(name + ".weight", out, in), vector(name + ".bias", out));
        }

        Norm norm(String name, int length, float epsilon) throws IOException {
            return new Norm(vector(name + ".weight", length), vector(name + ".bias", length), epsilon);
        }
    }
}
