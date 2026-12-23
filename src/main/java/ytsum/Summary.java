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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * One finished summary and the settings that produced it. {@code request} is the user's own words, or empty.
 * {@code model} is the one that wrote it; {@code note} says so when that is not the one that was asked.
 */
public record Summary(String id, String videoId, Instant createdAt, String model, String effort,
        String verbosity, String request, String text, long millis, String note) {

    /** Summaries kept before there were notes have none. */
    public Summary {
        note = note == null ? "" : note;
    }

    private static final Pattern MARKS = Pattern.compile("(?m)^\\s*(#{1,6}|[-*•]|\\d+[.)])\\s+|\\*|`");

    /** The summary as plain passages of a few sentences, for searching: its paragraphs, without Markdown's marks. */
    public List<String> passages() {
        List<String> out = new ArrayList<>();
        StringBuilder passage = new StringBuilder();
        for (String block : text.split("\\n\\s*\\n")) {
            String plain = MARKS.matcher(block).replaceAll("").strip().replaceAll("\\s+", " ");
            if (plain.isEmpty()) {
                continue;
            }
            passage.append(passage.isEmpty() ? "" : " ").append(plain);
            if (passage.length() >= Transcript.PASSAGE_CHARS) {
                out.add(passage.toString());
                passage.setLength(0);
            }
        }
        if (!passage.isEmpty()) {
            out.add(passage.toString());
        }
        return out;
    }
}
