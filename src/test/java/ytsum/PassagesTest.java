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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What is searched is cut into passages: a transcript by its lines, a summary by its paragraphs. */
class PassagesTest {
    @Test
    void aTranscriptsPassagesAreRunsOfItsLinesAndKnowTheirTimes() {
        List<Video.Cue> cues = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            cues.add(new Video.Cue(i * 20_000, "Line " + i + " " + "word ".repeat(39).strip()));
        }
        Transcript transcript = Transcript.of(cues);
        List<String> passages = transcript.passages();
        // Each line is 202 characters with its space, so a passage closes after two.
        assertEquals(5, passages.size());
        assertEquals(String.join(" ", transcript.line(2), transcript.line(3)), passages.get(1));
        assertEquals(String.join(" ", passages), transcript.text().strip());
        assertEquals(List.of(40, 60, 60, 80),
                List.of(transcript.secondsIn(1, 0), transcript.secondsIn(1, 202), transcript.secondsIn(1, 400), transcript.secondsIn(2, 0)));
        assertEquals(List.of(), Transcript.of(List.of()).passages());
    }

    @Test
    void aSummarysPassagesAreItsParagraphsWithoutMarkdown() {
        String long1 = "First point. ".repeat(40).strip();
        Summary summary = Samples.summary(Samples.id(1), Samples.TEA, "2026-01-01T00:00:00Z",
                "## Brewing\n\nWater at **ninety** degrees [0:20].\n\n" + long1 + "\n\n1. Steep `three` minutes\n   * then *pour* [0:40]\n");
        assertEquals(List.of("Brewing Water at ninety degrees [0:20]. " + long1, "Steep three minutes then pour [0:40]"),
                summary.passages());
    }
}
