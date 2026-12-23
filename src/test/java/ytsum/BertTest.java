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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * {@code tiny-bert} is a two-layer BERT of random weights with a vocabulary of forty pieces, and
 * {@code expected.json} is what the reference implementation (PyTorch with Hugging Face's transformers)
 * reads each text as and answers for it. Every weight is a number that a 16-bit float holds exactly,
 * so keeping the weights at half precision loses nothing here and the answers have to agree closely.
 */
class BertTest {
    private static Path model() throws Exception {
        return Path.of(BertTest.class.getResource("/tiny-bert").toURI());
    }

    @Test
    void readsAndAnswersAsTheReferenceImplementationDoes() throws Exception {
        Bert bert = Bert.load(model(), "", 0);
        assertEquals("tiny-bert", bert.name());
        for (JsonNode expected : Json.MAPPER.readTree(model().resolve("expected.json").toFile())) {
            String text = expected.path("text").asString();
            assertArrayEquals(Json.MAPPER.treeToValue(expected.path("ids"), int[].class), bert.pieces(text), text);
            assertArrayEquals(Json.MAPPER.treeToValue(expected.path("vector"), float[].class), bert.passage(text), 2e-5f, text);
        }
    }

    @Test
    void putsTheModelsPrefixBeforeAQuery() throws Exception {
        Bert bert = Bert.load(model(), "the kettle ", 0);
        assertArrayEquals(bert.passage("the kettle sings"), bert.query("sings"));
    }

    @Test
    void refusesAModelItCannotRun(@TempDir Path dir) throws Exception {
        for (String name : new String[] {"vocab.txt", "model.safetensors"}) {
            Files.copy(model().resolve(name), dir.resolve(name));
        }
        Files.writeString(dir.resolve("config.json"),
                Files.readString(model().resolve("config.json")).replace("\"gelu\"", "\"relu\""));
        assertThrows(IllegalArgumentException.class, () -> Bert.load(dir, "", 0));
    }
}
