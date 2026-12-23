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
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;

/**
 * Everything kept: each video with its captions in {@code videos/<video id>.json}, each summary in
 * {@code summaries/<summary id>.json}. All of it is read into memory at the start, which for one
 * person's history needs no database, and handed to the {@link Index} to be searched. File names are
 * made only from ids this program has checked or made itself.
 */
public final class Library {
    private static final System.Logger LOG = System.getLogger(Library.class.getName());
    private static final Pattern SUMMARY_ID = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    public record Entry(Video video, Transcript transcript) {}

    /** Where a search looks. {@code ALL} is titles, creators, transcripts and summaries together. */
    public enum Scope { ALL, TITLE, TITLE_CREATOR, TRANSCRIPT, SUMMARY }

    /** {@code BEST} is best answer first for a search, and newest first when nothing is searched for. */
    public enum Sort { BEST, TIME, CREATOR }

    /** {@code text} empty finds everything; {@code channelId}, {@code from} and {@code to} narrow when not null. */
    public record Query(String text, Scope scope, String channelId, Instant from, Instant to, Sort sort) {}

    /** A summary as a list shows it, without its text. */
    public record Ref(String id, Instant createdAt, String model, String effort, String verbosity, String request) {
        static Ref of(Summary s) {
            return new Ref(s.id(), s.createdAt(), s.model(), s.effort(), s.verbosity(), s.request());
        }
    }

    /**
     * A place that answers a search: a moment of the video, {@code seconds} in, or a passage of the
     * summary {@code summary}; the other of the two is null. {@code marks} are the ranges of {@code text}
     * where the search's words were found. {@code meaning} when none was, and the place was found by
     * what it is about.
     */
    public record Hit(Integer seconds, String summary, String text, List<int[]> marks, boolean meaning) {}

    /** A video in the history: its summaries inside the period asked for, newest first. */
    public record Item(Video video, List<Ref> summaries, List<Hit> hits) {}

    /** {@code reading} counts the texts not yet searchable by meaning, their vectors still being made. */
    public record Page(List<Item> items, boolean more, int reading) {}

    public record Channel(String id, String name, int videos) {}

    private final Path videoDir;
    private final Path summaryDir;
    private final Index index;
    private final Map<String, Entry> videos = new HashMap<>();
    private final Map<String, Summary> summaries = new HashMap<>();

    private Library(Path dir, Optional<Embedder> embedder) throws IOException {
        this.videoDir = Files.createDirectories(dir.resolve("videos"));
        this.summaryDir = Files.createDirectories(dir.resolve("summaries"));
        this.index = new Index(dir.resolve("vectors"), embedder);
    }

    /** Without an {@code embedder} the library is searched by words alone. */
    public static Library open(Path dir, Optional<Embedder> embedder) {
        try {
            Library library = new Library(dir, embedder);
            for (Path file : jsonFiles(library.videoDir)) {
                library.read(file, Video.Stored.class).ifPresent(
                        s -> library.videos.put(s.video().id(), new Entry(s.video(), Transcript.of(s.cues()))));
            }
            for (Path file : jsonFiles(library.summaryDir)) {
                library.read(file, Summary.class).ifPresent(s -> library.summaries.put(s.id(), s));
            }
            library.videos.keySet().forEach(library::index);
            LOG.log(System.Logger.Level.INFO, "library videos={0} summaries={1}",
                    library.videos.size(), library.summaries.size());
            return library;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Path> jsonFiles(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().toList();
        }
    }

    private <T> Optional<T> read(Path file, Class<T> type) {
        try {
            return Optional.of(Json.MAPPER.readValue(file.toFile(), type));
        } catch (JacksonException e) {
            LOG.log(System.Logger.Level.WARNING, "skipped unreadable file " + file, e);
            return Optional.empty();
        }
    }

    public static boolean summaryId(String id) {
        return id != null && SUMMARY_ID.matcher(id).matches();
    }

    public synchronized Optional<Entry> video(String id) {
        return Optional.ofNullable(videos.get(id));
    }

    public synchronized Optional<Summary> summary(String id) {
        return Optional.ofNullable(summaries.get(id));
    }

    public synchronized Entry add(Video.Stored stored) {
        need(VideoId.valid(stored.video().id()), "video id");
        write(videoDir.resolve(stored.video().id() + ".json"), stored);
        Entry entry = new Entry(stored.video(), Transcript.of(stored.cues()));
        videos.put(stored.video().id(), entry);
        index(stored.video().id());
        return entry;
    }

    /** False, with nothing kept, when the summary's video is no longer here. */
    public synchronized boolean add(Summary summary) {
        need(summaryId(summary.id()), "summary id");
        if (!videos.containsKey(summary.videoId())) {
            return false;
        }
        write(summaryDir.resolve(summary.id() + ".json"), summary);
        summaries.put(summary.id(), summary);
        index(summary.videoId());
        return true;
    }

    /** Forgets a summary. A video's last summary takes the video with it, since nothing would list it. */
    public synchronized boolean removeSummary(String id) {
        Summary summary = summaries.get(id);
        if (summary == null) {
            return false;
        }
        if (summariesOf(summary.videoId()).size() == 1) {
            return removeVideo(summary.videoId());
        }
        summaries.remove(id);
        delete(summaryDir.resolve(id + ".json"));
        index(summary.videoId());
        return true;
    }

    /** Forgets a video: its captions, every summary of it, and what was made of them for searching. */
    public synchronized boolean removeVideo(String id) {
        if (videos.remove(id) == null) {
            return false;
        }
        for (Ref summary : summariesOf(id)) {
            summaries.remove(summary.id());
            delete(summaryDir.resolve(summary.id() + ".json"));
        }
        delete(videoDir.resolve(id + ".json"));
        index.remove(id);
        LOG.log(System.Logger.Level.INFO, "removed video={0}", id);
        return true;
    }

    /** Gives the index the video as it now is: its transcript and each of its summaries. */
    private void index(String videoId) {
        Entry entry = videos.get(videoId);
        List<Index.Text> texts = new ArrayList<>();
        texts.add(new Index.Text(videoId, false, entry.transcript().passages()));
        summaries.values().stream().filter(s -> s.videoId().equals(videoId)).sorted(Comparator.comparing(Summary::createdAt))
                .forEach(s -> texts.add(new Index.Text(s.id(), true, s.passages())));
        index.put(entry.video(), texts);
    }

    /** Written beside the file and moved into place, so a file is never left half written. */
    private static void write(Path file, Object value) {
        try {
            Path part = file.resolveSibling(file.getFileName() + ".part");
            Files.write(part, Json.MAPPER.writeValueAsBytes(value));
            Files.move(part, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void need(boolean ok, String what) {
        if (!ok) {
            throw new IllegalArgumentException("not a " + what);
        }
    }

    /** The summaries of one video, newest first. */
    public synchronized List<Ref> summariesOf(String videoId) {
        return summaries.values().stream().filter(s -> s.videoId().equals(videoId))
                .sorted(Comparator.comparing(Summary::createdAt).reversed()).map(Ref::of).toList();
    }

    /** The creators of the videos that have a summary, by name, each under the name its newest video gives. */
    public synchronized List<Channel> channels() {
        Map<String, List<Video>> byChannel = new TreeMap<>();
        for (Summary s : summaries.values()) {
            Entry entry = videos.get(s.videoId());
            if (entry != null) {
                List<Video> list = byChannel.computeIfAbsent(entry.video().channelId(), k -> new ArrayList<>());
                if (!list.contains(entry.video())) {
                    list.add(entry.video());
                }
            }
        }
        return byChannel.entrySet().stream()
                .map(e -> new Channel(e.getKey(),
                        e.getValue().stream().max(Comparator.comparing(Video::fetchedAt)).orElseThrow().channel(),
                        e.getValue().size()))
                .sorted(Comparator.comparing(c -> c.name().toLowerCase()))
                .toList();
    }

    /** The videos that have a summary and fit the query, {@code limit} of them from the {@code offset}th. */
    public synchronized Page history(Query query, int offset, int limit) {
        Map<String, List<Summary>> byVideo = new HashMap<>();
        for (Summary s : summaries.values()) {
            Entry entry = videos.get(s.videoId());
            boolean inPeriod = (query.from() == null || !s.createdAt().isBefore(query.from()))
                    && (query.to() == null || s.createdAt().isBefore(query.to()));
            if (inPeriod && entry != null
                    && (query.channelId() == null || query.channelId().equals(entry.video().channelId()))) {
                byVideo.computeIfAbsent(s.videoId(), k -> new ArrayList<>()).add(s);
            }
        }
        byVideo.values().forEach(list -> list.sort(Comparator.comparing(Summary::createdAt).reversed()));
        Comparator<String> newest = Comparator.comparing((String id) -> byVideo.get(id).getFirst().createdAt()).reversed();

        Optional<Index.Found> found = query.text().isBlank() ? Optional.empty()
                : Optional.of(index.search(query.text(), query.scope(), byVideo.keySet()));
        List<String> listed = new ArrayList<>(found.map(Index.Found::videos).orElseGet(() -> List.copyOf(byVideo.keySet())));
        if (query.sort() == Sort.CREATOR) {
            listed.sort(Comparator.comparing((String id) -> videos.get(id).video().channel().toLowerCase())
                    .thenComparing(newest));
        } else if (query.sort() == Sort.TIME || found.isEmpty()) {
            listed.sort(newest);
        }
        int from = Math.min(Math.max(offset, 0), listed.size());
        int to = Math.min(from + Math.max(limit, 1), listed.size());
        List<Item> items = new ArrayList<>();
        for (String id : listed.subList(from, to)) {
            Entry entry = videos.get(id);
            List<Hit> hits = found.map(f -> index.spots(f, id)).orElse(List.of()).stream().map(spot -> spot.summary()
                    ? new Hit(null, spot.textId(), spot.text(), spot.marks(), spot.byMeaning())
                    : new Hit(entry.transcript().secondsIn(spot.passage(), spot.at()), null, spot.text(),
                            spot.marks(), spot.byMeaning())).toList();
            items.add(new Item(entry.video(), byVideo.get(id).stream().map(Ref::of).toList(), hits));
        }
        return new Page(items, to < listed.size(), index.reading());
    }
}
