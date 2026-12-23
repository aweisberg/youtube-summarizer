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
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Text as the numbered word pieces an uncased BERT model reads: lower case, accents dropped, each
 * punctuation mark apart, and each word cut into the longest pieces the model's vocabulary holds. It
 * follows the model's reference tokenizer step for step, since the model only understands text cut the
 * way its training text was.
 */
final class WordPiece {
    private static final int MOST_WORD_CHARS = 100;

    private final Map<String, Integer> ids;
    private final int unknown;
    private final int first;
    private final int last;

    private WordPiece(Map<String, Integer> ids) {
        this.ids = ids;
        this.unknown = special("[UNK]");
        this.first = special("[CLS]");
        this.last = special("[SEP]");
    }

    /** {@code vocabulary} is the model's {@code vocab.txt}: one piece a line, numbered from zero. */
    static WordPiece load(Path vocabulary) throws IOException {
        Map<String, Integer> ids = new HashMap<>();
        for (String piece : Files.readAllLines(vocabulary)) {
            ids.put(piece, ids.size());
        }
        return new WordPiece(ids);
    }

    private int special(String piece) {
        Integer id = ids.get(piece);
        if (id == null) {
            throw new IllegalArgumentException("the vocabulary has no " + piece);
        }
        return id;
    }

    /** The pieces of {@code text} between the model's opening and closing marks, {@code most} numbers at most. */
    int[] ids(String text, int most) {
        int[] out = new int[most];
        int n = 0;
        out[n++] = first;
        for (String word : words(text)) {
            n = pieces(word, out, n, most - 1);
            if (n == most - 1) {
                break;
            }
        }
        out[n++] = last;
        return Arrays.copyOf(out, n);
    }

    private static List<String> words(String text) {
        StringBuilder kept = new StringBuilder(text.length());
        text.codePoints().forEach(c -> {
            if (space(c)) {
                kept.append(' ');
            } else if (c != 0 && c != 0xFFFD && !control(c)) {
                kept.appendCodePoint(c);
            }
        });
        String plain = Normalizer.normalize(kept.toString().toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        Runnable end = () -> {
            if (!word.isEmpty()) {
                words.add(word.toString());
                word.setLength(0);
            }
        };
        plain.codePoints().forEach(c -> {
            if (Character.getType(c) == Character.NON_SPACING_MARK) {
                return;
            }
            if (space(c)) {
                end.run();
            } else if (punctuation(c) || ideograph(c)) {
                end.run();
                words.add(Character.toString(c));
            } else {
                word.appendCodePoint(c);
            }
        });
        end.run();
        return words;
    }

    /** Adds the pieces of one word from {@code n} on, stopping at {@code limit}; returns the new count. */
    private int pieces(String word, int[] out, int n, int limit) {
        if (word.length() > MOST_WORD_CHARS) {
            return add(out, n, limit, unknown);
        }
        int began = n;
        int from = 0;
        while (from < word.length()) {
            int to = word.length();
            Integer id = null;
            while (to > from && (id = ids.get((from > 0 ? "##" : "") + word.substring(from, to))) == null) {
                to--;
            }
            if (id == null) {
                // A word with a part the vocabulary lacks is unknown as a whole.
                return add(out, began, limit, unknown);
            }
            n = add(out, n, limit, id);
            from = to;
        }
        return n;
    }

    private static int add(int[] out, int n, int limit, int id) {
        if (n < limit) {
            out[n++] = id;
        }
        return n;
    }

    private static boolean space(int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || Character.getType(c) == Character.SPACE_SEPARATOR;
    }

    private static boolean control(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE,
                    Character.UNASSIGNED -> true;
            default -> false;
        };
    }

    private static boolean punctuation(int c) {
        if ((c >= 33 && c <= 47) || (c >= 58 && c <= 64) || (c >= 91 && c <= 96) || (c >= 123 && c <= 126)) {
            return true;
        }
        return switch (Character.getType(c)) {
            case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                    Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION,
                    Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION -> true;
            default -> false;
        };
    }

    /** Chinese characters are read one at a time. */
    private static boolean ideograph(int c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0x20000 && c <= 0x2A6DF)
                || (c >= 0x2A700 && c <= 0x2B73F) || (c >= 0x2B740 && c <= 0x2B81F) || (c >= 0x2B820 && c <= 0x2CEAF)
                || (c >= 0xF900 && c <= 0xFAFF) || (c >= 0x2F800 && c <= 0x2FA1F);
    }
}
