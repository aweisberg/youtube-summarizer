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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Invented videos, and stand-ins for YouTube and Claude, shared by the tests. */
final class Samples {
    private Samples() {}

    static final String TEA = "aaaaaaaaaaa";
    static final String KNOTS = "bbbbbbbbbbb";

    /** A video of {@code channel} whose captions are {@code lines}, one every twenty seconds. */
    static Video.Stored video(String id, String title, String channel, String... lines) {
        List<Video.Cue> cues = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            cues.add(new Video.Cue(i * 20_000, lines[i]));
        }
        return new Video.Stored(new Video(id, title, channel, "UC" + channel.toLowerCase().replace(" ", ""),
                lines.length * 20, "2026-01-0" + (1 + id.charAt(0) % 9), "en", "auto",
                Instant.parse("2026-02-01T00:00:00Z")), cues);
    }

    static Video.Stored tea() {
        return video(TEA, "Brewing oolong at home", "Willow Kettle",
                "Today we brew oolong tea.", "Heat the water to ninety degrees.", "Steep for three minutes then pour.");
    }

    static Video.Stored knots() {
        return video(KNOTS, "Five knots every sailor needs", "Harbor Lines",
                "The bowline is the king of knots.", "A clove hitch holds a fender.", "Practice until you can tie them blind.");
    }

    static Summary summary(String id, String videoId, String at) {
        return summary(id, videoId, at, "A summary. [0:20]");
    }

    static Summary summary(String id, String videoId, String at, String text) {
        return new Summary(id, videoId, Instant.parse(at), "opus", "high", "standard", "", text, 1200, "");
    }

    /** A library that is searched by words alone. */
    static Library library(Path dir) {
        return Library.open(dir, Optional.empty());
    }

    /** Waits until the library has made the vectors of everything in it. */
    static void settle(Library library) throws InterruptedException {
        Library.Query all = new Library.Query("", Library.Scope.ALL, null, null, null, Library.Sort.TIME);
        for (int i = 0; i < 2000 && library.history(all, 0, 1).reading() > 0; i++) {
            Thread.sleep(5);
        }
    }

    /** The words of a hit that were marked as found. */
    static List<String> marked(Library.Hit hit) {
        return hit.marks().stream().map(range -> hit.text().substring(range[0], range[1])).toList();
    }

    /**
     * Stands in for an embedding model: a text is about tea, about sailing, both or neither, going by a
     * few words it may hold, and its vector says which. It counts the passages it was given.
     */
    static final class Topics implements Embedder {
        private static final List<List<String>> TOPICS = List.of(
                List.of("tea", "oolong", "brew", "steep", "warm drink"),
                List.of("knot", "bowline", "hitch", "sailor", "rope"));
        final AtomicInteger passages = new AtomicInteger();

        @Override
        public String name() {
            return "topics";
        }

        @Override
        public float least() {
            return 0.5f;
        }

        @Override
        public float[] passage(String text) {
            passages.incrementAndGet();
            return query(text);
        }

        @Override
        public float[] query(String text) {
            float[] vector = new float[TOPICS.size()];
            float length = 0;
            for (int i = 0; i < vector.length; i++) {
                vector[i] = TOPICS.get(i).stream().anyMatch(text.toLowerCase()::contains) ? 1 : 0;
                length += vector[i];
            }
            for (int i = 0; i < vector.length && length > 0; i++) {
                vector[i] /= (float) Math.sqrt(length);
            }
            return vector;
        }
    }

    static String id(int n) {
        return "00000000-0000-0000-0000-%012d".formatted(n);
    }

    /** Gives the videos it was built with, and counts how often it was asked. */
    static final class Source implements VideoSource {
        final List<String> asked = new ArrayList<>();
        private final List<Video.Stored> known;

        Source(Video.Stored... known) {
            this.known = List.of(known);
        }

        @Override
        public Video.Stored fetch(String videoId) throws Unavailable {
            asked.add(videoId);
            return known.stream().filter(v -> v.video().id().equals(videoId)).findFirst()
                    .orElseThrow(() -> new Unavailable("This video has no captions, so there is nothing to summarize."));
        }
    }

    /** Answers with {@code answer}, in two pieces, and keeps what it was asked. */
    static final class Writer implements Assistant {
        final List<String> prompts = new ArrayList<>();
        /** The models whose safety checks refuse, after a first half of an answer, and the category each gives. */
        final Map<String, String> declines = new HashMap<>();
        /** The models from which the claude program turns to another by itself, and to which. */
        final Map<String, String> fallsBack = new HashMap<>();
        private final String answer;

        Writer(String answer) {
            this.answer = answer;
        }

        @Override
        public Answer ask(String model, String effort, String prompt, Consumer<String> soFar) throws Failed {
            prompts.add(model + "/" + effort + "\n" + prompt);
            if (answer == null) {
                throw new Failed("Claude gave no answer.");
            }
            soFar.accept(answer.substring(0, answer.length() / 2));
            Refusal refusal = new Refusal(model, declines.getOrDefault(model, "cyber"), "Declined by " + model + ".");
            if (declines.containsKey(model)) {
                soFar.accept("");
                throw new Declined(List.of(refusal));
            }
            soFar.accept(answer);
            return fallsBack.containsKey(model) ? new Answer(answer, fallsBack.get(model), List.of(refusal))
                    : new Answer(answer, model, List.of());
        }
    }

    /** An executable shell script, to stand in for yt-dlp or claude. */
    static Path script(Path dir, String name, String body) {
        try {
            Path file = dir.resolve(name);
            Files.writeString(file, "#!/bin/bash\n" + body);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
