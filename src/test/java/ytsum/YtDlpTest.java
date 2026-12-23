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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** yt-dlp is stood in for by a script: asked to describe, it prints {@code info}; asked for captions, it writes them. */
class YtDlpTest {
    @TempDir
    Path dir;

    private static final String INFO = "{\"id\":\"aaaaaaaaaaa\",\"title\":\"Brewing oolong\",\"channel\":\"Willow Kettle\","
            + "\"channel_id\":\"UCwk\",\"duration\":61.4,\"upload_date\":\"20260105\",\"language\":\"en\","
            + "\"subtitles\":{},\"automatic_captions\":{\"en\":[],\"en-orig\":[],\"fr\":[]}}";
    private static final String CAPTIONS = "{\"events\":[{\"tStartMs\":1200,\"segs\":[{\"utf8\":\"Heat\"},{\"utf8\":\" the water\"}]}]}";

    private YtDlp ytDlp(String info, String captions) {
        String log = dir.resolve("calls.txt").toString();
        String body = "printf '%s ' \"$@\" >> '" + log + "'; echo >> '" + log + "'\n"
                + "case \"$*\" in\n"
                + "  *--dump-single-json*) " + info + " ;;\n"
                + "  *) " + captions + " ;;\n"
                + "esac\n";
        return new YtDlp(Samples.script(dir, "yt-dlp", body), dir.resolve("work"), "/usr/bin:/bin");
    }

    private static String print(String text) {
        return "printf '%s' '" + text + "'";
    }

    @Test
    void describesThenDownloadsTheOneTrackChosen() throws Exception {
        YtDlp ytDlp = ytDlp(print(INFO), print(CAPTIONS) + " > captions.en-orig.json3");
        Video.Stored fetched = ytDlp.fetch(Samples.TEA);

        Video video = fetched.video();
        assertEquals(List.of("aaaaaaaaaaa", "Brewing oolong", "Willow Kettle", "UCwk", "61", "2026-01-05", "en", "auto"),
                List.of(video.id(), video.title(), video.channel(), video.channelId(),
                        String.valueOf(video.durationSeconds()), video.published(), video.language(), video.captions()));
        assertEquals(List.of(new Video.Cue(1200, "Heat the water")), fetched.cues());

        List<String> calls = Files.readAllLines(dir.resolve("calls.txt"));
        String common = "--ignore-config --no-playlist --skip-download --no-warnings --no-progress ";
        assertEquals(common + "--dump-single-json -- https://www.youtube.com/watch?v=aaaaaaaaaaa ", calls.get(0));
        assertTrue(calls.get(1).startsWith(common + "--load-info-json "), calls.get(1));
        assertTrue(calls.get(1).contains(" --write-auto-subs --sub-langs en-orig --sub-format json3 --paths "), calls.get(1));
        assertEquals(2, calls.size());
        try (Stream<Path> left = Files.list(dir.resolve("work"))) {
            assertEquals(List.of(), left.toList(), "the temporary folder is removed");
        }
    }

    private String refusal(YtDlp ytDlp, String id) {
        return assertThrows(VideoSource.Unavailable.class, () -> ytDlp.fetch(id)).getMessage();
    }

    @Test
    void saysWhyAVideoCannotBeSummarized() throws IOException {
        assertEquals("Private video. Sign in if you've been granted access to this video",
                refusal(ytDlp("echo \"ERROR: [youtube] aaaaaaaaaaa: Private video. Sign in if you've been granted access "
                        + "to this video\" >&2; exit 1", "exit 1"), Samples.TEA));
        assertEquals("This video has no captions, so there is nothing to summarize.",
                refusal(ytDlp(print("{\"id\":\"aaaaaaaaaaa\",\"subtitles\":{},\"automatic_captions\":{}}"), "exit 0"),
                        Samples.TEA));
        assertEquals("YouTube listed captions for this video but did not deliver them.",
                refusal(ytDlp(print(INFO), "exit 0"), Samples.TEA));
        assertEquals("yt-dlp's answer about the video could not be read.", refusal(ytDlp("echo not-json", "exit 0"), Samples.TEA));
    }

    @Test
    void neverPassesAnythingButAVideoId() {
        YtDlp ytDlp = ytDlp(print(INFO), "exit 0");
        assertThrows(IllegalArgumentException.class, () -> ytDlp.fetch("--exec=rm -r"));
        assertThrows(IllegalArgumentException.class, () -> ytDlp.fetch("aaaaaaaaaa;"));
        assertTrue(Files.notExists(dir.resolve("calls.txt")));
    }
}
