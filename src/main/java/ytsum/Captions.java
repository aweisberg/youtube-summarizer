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

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** Reading what yt-dlp reports: which caption track to take, and the captions in YouTube's json3 form. */
public final class Captions {
    private Captions() {}

    /** A caption track by yt-dlp's name for it. {@code auto} tracks are speech recognition. */
    public record Track(String lang, boolean auto) {}

    /**
     * The track closest to what was said: in the language spoken, the uploader's captions, else speech
     * recognition of the original sound, never a machine translation of it. When the language spoken is
     * not known, the one recognized original there is, else the uploader's English or first captions,
     * else recognized English.
     */
    public static Optional<Track> choose(JsonNode info) {
        List<String> manual = langs(info.path("subtitles"));
        List<String> auto = langs(info.path("automatic_captions"));
        String spoken = spoken(info);
        if (!spoken.isEmpty()) {
            Optional<String> own = manual.stream().filter(l -> l.equals(spoken) || l.startsWith(spoken + "-")).findFirst();
            if (own.isPresent()) {
                return own.map(l -> new Track(l, false));
            }
            for (String recognized : List.of(spoken + "-orig", spoken)) {
                if (auto.contains(recognized)) {
                    return Optional.of(new Track(recognized, true));
                }
            }
        }
        List<String> originals = auto.stream().filter(l -> l.endsWith("-orig")).toList();
        if (originals.size() == 1) {
            return Optional.of(new Track(originals.getFirst(), true));
        }
        Optional<String> english = manual.stream().filter(l -> l.equals("en") || l.startsWith("en-")).findFirst();
        if (english.isPresent() || !manual.isEmpty()) {
            return Optional.of(new Track(english.orElse(manual.getFirst()), false));
        }
        return auto.contains("en") ? Optional.of(new Track("en", true)) : Optional.empty();
    }

    /**
     * The language spoken in the video, without its region, or empty when it is not known. A video may
     * carry dubbed sound tracks, each with its own recognized "original" captions, and yt-dlp may then
     * report a dub's language as the video's. So the sound track YouTube marks as the original decides,
     * and only without one does yt-dlp's word.
     */
    private static String spoken(JsonNode info) {
        String language = info.path("language").asString("");
        for (JsonNode format : info.path("formats")) {
            if (format.path("language_preference").asInt(-1) > 0 && !format.path("language").asString("").isEmpty()) {
                language = format.path("language").asString();
                break;
            }
        }
        return language.replaceFirst("-.*", "");
    }

    /** Track names fit to pass to yt-dlp; {@code live_chat} is a chat replay, not captions. */
    private static List<String> langs(JsonNode tracks) {
        List<String> out = new ArrayList<>();
        for (String name : tracks.propertyNames()) {
            if (name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}") && !name.equals("live_chat")) {
                out.add(name);
            }
        }
        return out;
    }

    /** The captions of a json3 file. Events without words, and the bare line breaks between them, are skipped. */
    public static List<Video.Cue> parseJson3(JsonNode root) {
        List<Video.Cue> cues = new ArrayList<>();
        for (JsonNode event : root.path("events")) {
            JsonNode segs = event.path("segs");
            if (!segs.isArray()) {
                continue;
            }
            StringBuilder text = new StringBuilder();
            for (JsonNode seg : segs) {
                text.append(seg.path("utf8").asString(""));
            }
            if (!text.toString().isBlank()) {
                cues.add(new Video.Cue((int) Math.min(event.path("tStartMs").asLong(0), Integer.MAX_VALUE),
                        text.toString()));
            }
        }
        return cues;
    }
}
