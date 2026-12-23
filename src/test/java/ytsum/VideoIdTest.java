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

import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class VideoIdTest {
    @ParameterizedTest
    @CsvSource({
        "dQw4w9WgXcQ",
        "'  dQw4w9WgXcQ  '",
        "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://www.youtube.com/watch?feature=share&v=dQw4w9WgXcQ&t=42s",
        "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
        "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
        "youtube.com/watch?v=dQw4w9WgXcQ",
        "https://youtu.be/dQw4w9WgXcQ?si=abc",
        "https://www.youtube.com/shorts/dQw4w9WgXcQ",
        "https://www.youtube.com/live/dQw4w9WgXcQ?feature=shared",
        "https://www.youtube.com/embed/dQw4w9WgXcQ",
        "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
    })
    void findsTheIdInWhatWasPasted(String pasted) {
        assertEquals(Optional.of("dQw4w9WgXcQ"), VideoId.parse(pasted));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "hello", "dQw4w9WgXc", "dQw4w9WgXcQQ", "https://example.com/watch?v=dQw4w9WgXcQ",
        "https://youtube.com.evil.example/watch?v=dQw4w9WgXcQ", "https://www.youtube.com/watch?v=../../etc",
        "https://www.youtube.com/watch?v=dQw4w9WgXc;", "https://youtu.be/--exec=x1", "https://www.youtube.com/playlist?list=PL1",
        "http://[bad", "dQw4w9WgXc\n",
    })
    void refusesEverythingElse(String pasted) {
        assertEquals(Optional.empty(), VideoId.parse(pasted));
    }
}
