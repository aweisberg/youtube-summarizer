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

class TranscriptTest {
    @Test
    void gathersCaptionsIntoLinesOfAboutFifteenSeconds() {
        List<Video.Cue> cues = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            cues.add(new Video.Cue(i * 4000, " word" + i + "\n"));
        }
        cues.add(4, new Video.Cue(15_500, " \n "));
        Transcript t = Transcript.of(cues);

        assertEquals(3, t.lines());
        assertEquals("word0 word1 word2 word3", t.line(0));
        assertEquals("word4 word5 word6 word7", t.line(1));
        assertEquals("word8 word9 word10 word11", t.line(2));
        assertEquals(List.of(0, 16, 32), List.of(t.secondsAt(0), t.secondsAt(1), t.secondsAt(2)));
        assertEquals("[0:00] word0 word1 word2 word3\n[0:16] word4 word5 word6 word7\n[0:32] word8 word9 word10 word11\n",
                t.forPrompt());
    }

    @Test
    void findsTheLineOfAPlaceInTheText() {
        Transcript t = Transcript.of(Samples.tea().cues());
        String text = t.text();
        assertEquals(0, t.lineAt(0));
        assertEquals(1, t.lineAt(text.indexOf("ninety")));
        assertEquals(2, t.lineAt(text.indexOf("pour")));
        // A phrase is found across the end of one caption and the start of the next.
        assertEquals(0, t.lineAt(text.indexOf("tea. Heat")));
    }

    @Test
    void anEmptyTranscriptHasNoLines() {
        Transcript t = Transcript.of(List.of(new Video.Cue(0, "  ")));
        assertEquals(0, t.lines());
        assertEquals("", t.forPrompt());
    }

    @Test
    void writesTimesAsAClock() {
        assertEquals(List.of("0:00", "0:07", "12:34", "1:02:03", "10:00:00"),
                List.of(Transcript.clock(0), Transcript.clock(7), Transcript.clock(754), Transcript.clock(3723),
                        Transcript.clock(36000)));
    }
}
