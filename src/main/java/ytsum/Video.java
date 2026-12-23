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
import java.util.List;

/**
 * A video as it was when its captions were fetched. {@code published} is {@code yyyy-MM-dd} or null,
 * {@code captions} is {@code manual} (the uploader's) or {@code auto} (speech recognition).
 */
public record Video(String id, String title, String channel, String channelId, int durationSeconds,
        String published, String language, String captions, Instant fetchedAt) {

    /** One caption as YouTube timed it. */
    public record Cue(int startMs, String text) {}

    /** What {@code videos/<id>.json} holds: the video and its captions, kept whole so nothing needs YouTube again. */
    public record Stored(Video video, List<Cue> cues) {}
}
