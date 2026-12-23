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

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CaptionsTest {
    /**
     * {@code yt-dlp's language|the original sound track's|manual tracks|automatic tracks -> the track chosen},
     * with "auto:" before a recognized one. A video with an original sound track marked has a dubbed one too.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "en    | ''    | en,de      | en,en-orig,fr              | en",
        "en    | ''    | en-US,ja   | en,en-orig                 | en-US",
        "en-US | ''    | en,ja      | en,en-orig                 | en",
        "en    | ''    | de         | en,en-orig,de              | auto:en-orig",
        "ja    | ''    | en         | ja,ja-orig,en              | auto:ja-orig",
        "''    | ''    | en,de      | en                         | en",
        "''    | ''    | de,fr      | ''                         | de",
        "''    | ''    | ''         | fr-orig,en                 | auto:fr-orig",
        "fr    | ''    | ''         | fr,en                      | auto:fr",
        "ja    | ''    | en         | ''                         | en",
        "''    | ''    | ''         | en,es                      | auto:en",
        "''    | ''    | live_chat  | ''                         | none",
        "''    | ''    | ''         | es                         | none",
        "en    | ''    | 'en;rm -r' | ''                         | none",
        // Dubbed into Arabic and more, each dub with recognized captions of its own "original".
        "ar    | en-US | ''         | ab,ar-orig,ar,en-orig,en   | auto:en-orig",
        "ar    | en-US | ar,en      | ar-orig,en-orig            | en",
        "ar    | pt-BR | ''         | ar-orig,pt-orig,pt,en      | auto:pt-orig",
        "''    | ''    | ''         | ar-orig,en-orig,en         | auto:en",
    })
    void choosesTheTrackClosestToWhatWasSaid(String language, String original, String manual, String auto, String expected) {
        String formats = original.isEmpty() ? "{\"language\":\"en\",\"language_preference\":-1}"
                : "{\"language\":\"ar\",\"language_preference\":-1},{\"language\":\"%s\",\"language_preference\":10}"
                        .formatted(original);
        String info = "{\"language\":%s,\"formats\":[{\"vcodec\":\"vp9\"},%s],\"subtitles\":{%s},\"automatic_captions\":{%s}}"
                .formatted(language.isEmpty() ? "null" : "\"" + language + "\"", formats, tracks(manual), tracks(auto));
        Optional<Captions.Track> chosen = Captions.choose(Json.MAPPER.readTree(info));
        assertEquals(expected, chosen.map(t -> (t.auto() ? "auto:" : "") + t.lang()).orElse("none"));
    }

    private static String tracks(String names) {
        return names.isBlank() ? "" : String.join(",",
                List.of(names.split(",")).stream().map(n -> "\"" + n.strip() + "\":[]").toList());
    }

    @Test
    void readsCaptionsAndSkipsEventsWithoutWords() {
        String json3 = """
                {"events":[
                  {"tStartMs":0,"dDurationMs":9000,"id":1},
                  {"tStartMs":320,"segs":[{"utf8":"We're"},{"utf8":" no","tOffsetMs":200},{"utf8":" strangers"}]},
                  {"tStartMs":2100,"aAppend":1,"segs":[{"utf8":"\\n"}]},
                  {"tStartMs":2500,"segs":[{"utf8":"to love\\nyou know"}]}
                ]}""";
        assertEquals(List.of(new Video.Cue(320, "We're no strangers"), new Video.Cue(2500, "to love\nyou know")),
                Captions.parseJson3(Json.MAPPER.readTree(json3)));
        assertEquals(List.of(), Captions.parseJson3(Json.MAPPER.readTree("{\"wireMagic\":\"pb3\"}")));
    }
}
