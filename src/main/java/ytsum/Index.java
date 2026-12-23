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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.FieldType;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.IndexOptions;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause.Occur;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.DisjunctionMaxQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Matches;
import org.apache.lucene.search.MatchesIterator;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.Weight;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.QueryBuilder;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.VectorUtil;

/**
 * Finds videos by the words of a search and by what it means, and the passages that answer it.
 *
 * <p>Words are Lucene's work. A video is one document holding its title, its creator, its transcript
 * and its summaries, and it is found when every word of the search is somewhere in what the scope
 * covers: a word in any of its forms ("brewing" finds "brewed"), a phrase in double quotes exactly, and
 * a last word that is still being typed as the start of a word. Each passage is a document too, so that
 * the best places in a video can be ranked and the words found in them marked.
 *
 * <p>Meaning is an {@link Embedder}'s work. Every passage has a vector, and a passage is about the
 * search when its vector lies close to the search's. With a library of one person's videos there are
 * few enough passages to compare with every one of them, which is exact and needs no index. The
 * vectors are slow to make, so they are made in the background, one text at a time, and kept in
 * {@code vectors/<text id>.vec}; until a text's are made it is found by its words alone.
 *
 * <p>The two rankings are joined by giving each video the sum of {@code 1 / (60 + its place)} over the
 * rankings it is in, the usual way to join rankings whose scores cannot be compared. The Lucene index
 * lives in memory and is built again from the library at each start. File names are made from text ids,
 * which the {@link Library} has checked.
 */
final class Index {
    private static final System.Logger LOG = System.getLogger(Index.class.getName());
    private static final Pattern TERM = Pattern.compile("\"([^\"]+)\"|(\\S+)");
    private static final int SPOTS = 5;
    private static final int SPOTS_BY_MEANING = 3;
    /**
     * How alike a model finds a search and the passage that answers it differs too much from one search
     * to the next for a fixed line to tell an answer from a near miss. So a search is answered, by
     * meaning, by the passage closest to it and the few that come within this much of that one. Tried
     * on real transcripts, an answer the model does not put first it puts either this near or nowhere.
     */
    private static final float NEAR_THE_CLOSEST = 0.03f;
    private static final int MOST_BY_MEANING = 8;
    private static final int SNIPPET_CHARS = 300;
    private static final int RANK = 60;
    private static final FieldType WORDS = new FieldType();

    static {
        // Offsets say where in a passage a word was found, so that the page can mark it.
        WORDS.setIndexOptions(IndexOptions.DOCS_AND_FREQS_AND_POSITIONS_AND_OFFSETS);
        WORDS.setTokenized(true);
        WORDS.freeze();
    }

    /** One text of a video, in passages: its transcript, under the video's id, or a summary, under its own. */
    record Text(String id, boolean summary, List<String> passages) {}

    /**
     * A place that answers a search: {@code text} is the passage, or the part of a long one around the
     * first word found, and {@code marks} are the ranges of {@code text} where the words were found.
     * {@code at} is how far into the whole passage the first of them is. {@code byMeaning} when no word
     * was found, only what is meant; then {@code at} is zero.
     */
    record Spot(String textId, boolean summary, int passage, int at, String text, List<int[]> marks,
            boolean byMeaning) {}

    /** What a search found: the videos, best first, and what is needed to show each one's spots. */
    record Found(List<String> videos, Optional<Words> words, Set<String> byWords, Map<String, List<Meant>> byMeaning) {}

    /**
     * A search's words as two queries, for what holds every one of them and for what holds any, and how
     * well the best passage anywhere answers the second.
     */
    record Words(Query every, Query some, float bestPassage) {}

    private record Meant(Text text, int passage, float likeness) {}

    private record Wanted(String words, boolean quoted) {}

    private record Pick(Text text, int passage, List<int[]> marks, boolean byMeaning) {
        String key() {
            return text.id() + "/" + passage;
        }
    }

    private final Path vectorDir;
    private final Optional<Embedder> embedder;
    private final Analyzer exact = new StandardAnalyzer();
    private final Analyzer stemming = new EnglishAnalyzer();
    private final IndexWriter writer;
    private final SearcherManager searchers;
    private final Map<String, List<Text>> texts = new HashMap<>();
    private final Map<String, float[][]> vectors = new ConcurrentHashMap<>();
    private final Set<String> reading = ConcurrentHashMap.newKeySet();
    private final ExecutorService reader =
            Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("embedder").factory());

    Index(Path vectorDir, Optional<Embedder> embedder) {
        try {
            this.vectorDir = Files.createDirectories(vectorDir);
            this.embedder = embedder;
            Analyzer perField = new PerFieldAnalyzerWrapper(exact,
                    Map.of("title", stemming, "text", stemming, "sum", stemming));
            this.writer = new IndexWriter(new ByteBuffersDirectory(), new IndexWriterConfig(perField));
            this.searchers = new SearcherManager(writer, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The fields a scope covers. Those ending in {@code _x} hold words as written; the others hold their stems. */
    private static List<String> fields(Library.Scope scope) {
        return switch (scope) {
            case TITLE -> List.of("title", "title_x");
            case TITLE_CREATOR -> List.of("title", "title_x", "channel_x");
            case TRANSCRIPT -> List.of("text", "text_x");
            case SUMMARY -> List.of("sum", "sum_x");
            case ALL -> List.of("title", "title_x", "channel_x", "text", "text_x", "sum", "sum_x");
        };
    }

    /** Makes {@code now} what is searched of the video, in place of whatever was. */
    synchronized void put(Video video, List<Text> now) {
        Set<String> kept = new HashSet<>();
        now.forEach(text -> kept.add(text.id()));
        List<Text> before = texts.put(video.id(), List.copyOf(now));
        if (before != null) {
            before.stream().filter(text -> !kept.contains(text.id())).forEach(this::forget);
        }
        List<Document> documents = new ArrayList<>();
        Document whole = document(video.id(), "video");
        words(whole, "title", video.title());
        whole.add(new Field("channel_x", video.channel(), WORDS));
        for (Text text : now) {
            String field = text.summary() ? "sum" : "text";
            words(whole, field, String.join(" ", text.passages()));
            for (int n = 0; n < text.passages().size(); n++) {
                Document passage = document(video.id(), "passage");
                passage.add(new StoredField("t", text.id()));
                passage.add(new StoredField("n", n));
                words(passage, field, text.passages().get(n));
                documents.add(passage);
            }
        }
        documents.add(whole);
        try {
            writer.updateDocuments(new Term("v", video.id()), documents);
            searchers.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (embedder.isPresent()) {
            for (Text text : now) {
                if (!vectors.containsKey(text.id()) && !load(text) && reading.add(text.id())) {
                    reader.execute(() -> read(video.id(), text));
                }
            }
        }
    }

    synchronized void remove(String videoId) {
        List<Text> before = texts.remove(videoId);
        if (before != null) {
            before.forEach(this::forget);
        }
        try {
            writer.deleteDocuments(new Term("v", videoId));
            searchers.maybeRefreshBlocking();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How many texts are still waiting for their vectors, and so are found by their words alone. */
    int reading() {
        return reading.size();
    }

    private static Document document(String videoId, String kind) {
        Document document = new Document();
        document.add(new StringField("v", videoId, Field.Store.YES));
        document.add(new StringField("kind", kind, Field.Store.NO));
        return document;
    }

    private static void words(Document document, String field, String text) {
        document.add(new Field(field, text, WORDS));
        document.add(new Field(field + "_x", text, WORDS));
    }

    // ---- vectors ---------------------------------------------------------------------------------

    private Path file(Text text) {
        return vectorDir.resolve(text.id() + ".vec");
    }

    private void forget(Text text) {
        vectors.remove(text.id());
        try {
            Files.deleteIfExists(file(text));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Takes a text's vectors from its file, if they are there and are this model's for these passages. */
    private boolean load(Text text) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file(text))))) {
            if (!in.readUTF().equals(embedder.orElseThrow().name()) || in.readInt() != text.passages().hashCode()
                    || in.readInt() != text.passages().size()) {
                return false;
            }
            float[][] kept = new float[text.passages().size()][in.readInt()];
            for (float[] vector : kept) {
                for (int d = 0; d < vector.length; d++) {
                    vector[d] = in.readFloat();
                }
            }
            vectors.put(text.id(), kept);
            return true;
        } catch (NoSuchFileException e) {
            return false;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "vectors unreadable, making them again: " + file(text), e);
            return false;
        }
    }

    private void save(Text text, float[][] made) throws IOException {
        Path part = file(text).resolveSibling(text.id() + ".part");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(part)))) {
            out.writeUTF(embedder.orElseThrow().name());
            out.writeInt(text.passages().hashCode());
            out.writeInt(made.length);
            out.writeInt(made.length == 0 ? 0 : made[0].length);
            for (float[] vector : made) {
                for (float value : vector) {
                    out.writeFloat(value);
                }
            }
        }
        Files.move(part, file(text), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private synchronized boolean stillHeld(String videoId, Text text) {
        return texts.getOrDefault(videoId, List.of()).contains(text);
    }

    /** Makes a text's vectors, on the one thread that does. A text removed meanwhile is dropped. */
    private void read(String videoId, Text text) {
        long began = System.nanoTime();
        try {
            float[][] made = new float[text.passages().size()][];
            for (int p = 0; p < made.length; p++) {
                if (!stillHeld(videoId, text)) {
                    return;
                }
                made[p] = embedder.orElseThrow().passage(text.passages().get(p));
            }
            synchronized (this) {
                if (stillHeld(videoId, text)) {
                    save(text, made);
                    vectors.put(text.id(), made);
                }
            }
            LOG.log(System.Logger.Level.INFO, "vectors text={0} passages={1} millis={2} waiting={3}", text.id(),
                    made.length, String.valueOf((System.nanoTime() - began) / 1_000_000), reading.size() - 1);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "could not make the vectors of text " + text.id(), e);
        } finally {
            reading.remove(text.id());
        }
    }

    // ---- searching -------------------------------------------------------------------------------

    /** The words of a search: each word, or each phrase in double quotes, straight or as a phone curls them. */
    private static List<Wanted> wanted(String text) {
        List<Wanted> out = new ArrayList<>();
        Matcher m = TERM.matcher(text.replace('\u201c', '"').replace('\u201d', '"'));
        while (m.find()) {
            String words = m.group(1) != null ? m.group(1).strip() : m.group(2).replace("\"", "");
            if (!words.isEmpty()) {
                out.add(new Wanted(words, m.group(1) != null));
            }
        }
        return out;
    }

    /**
     * One word or phrase in any of the fields, or nothing for what is not worth looking for: a lone
     * comma, or outside a quoted phrase a word like "the", which would be found everywhere. It counts
     * for what its best field makes of it, a title for twice as much, and the mere start of a word for
     * little.
     */
    private Optional<Query> anywhere(Wanted wanted, boolean unfinished, List<String> fields) {
        if (!wanted.quoted() && new QueryBuilder(stemming).createPhraseQuery("text", wanted.words()) == null) {
            return Optional.empty();
        }
        List<Query> any = new ArrayList<>();
        for (String field : fields) {
            boolean asWritten = field.endsWith("_x");
            if (!asWritten && wanted.quoted()) {
                continue;
            }
            Query found = new QueryBuilder(asWritten ? exact : stemming).createPhraseQuery(field, wanted.words());
            if (found != null) {
                any.add(field.startsWith("title") ? new BoostQuery(found, 2) : found);
            }
            if (asWritten && unfinished) {
                any.add(new BoostQuery(new PrefixQuery(new Term(field, exact.normalize(field, wanted.words()))), 0.1f));
            }
        }
        return any.isEmpty() ? Optional.empty() : Optional.of(new DisjunctionMaxQuery(any, 0.1f));
    }

    /** The videos among {@code among} that answer {@code text}, best first. */
    Found search(String text, Library.Scope scope, Set<String> among) {
        List<Wanted> wanted = wanted(text);
        List<String> fields = fields(scope);
        boolean typing = !text.isEmpty() && !Character.isWhitespace(text.charAt(text.length() - 1));
        BooleanQuery.Builder every = new BooleanQuery.Builder();
        BooleanQuery.Builder some = new BooleanQuery.Builder();
        for (int i = 0; i < wanted.size(); i++) {
            Wanted w = wanted.get(i);
            anywhere(w, typing && i == wanted.size() - 1 && !w.quoted(), fields).ifPresent(query -> {
                every.add(query, Occur.MUST);
                some.add(query, Occur.SHOULD);
            });
        }
        List<String> byWords = new ArrayList<>();
        float[] bestPassage = new float[1];
        boolean anyWords = !some.build().clauses().isEmpty();
        if (anyWords) {
            Query videos = new BooleanQuery.Builder().add(every.build(), Occur.MUST)
                    .add(new TermQuery(new Term("kind", "video")), Occur.FILTER).build();
            Query passages = new BooleanQuery.Builder().add(some.build(), Occur.MUST)
                    .add(new TermQuery(new Term("kind", "passage")), Occur.FILTER)
                    .add(new TermInSetQuery("v", among.stream().map(BytesRef::new).toList()), Occur.FILTER).build();
            searching(searcher -> {
                for (ScoreDoc hit : searcher.search(videos, Math.max(1, searcher.getIndexReader().maxDoc())).scoreDocs) {
                    String video = searcher.storedFields().document(hit.doc).get("v");
                    if (among.contains(video)) {
                        byWords.add(video);
                    }
                }
                ScoreDoc[] best = searcher.search(passages, 1).scoreDocs;
                bestPassage[0] = best.length == 0 ? 0 : best[0].score;
            });
        }
        Optional<Words> words = anyWords ? Optional.of(new Words(every.build(), some.build(), bestPassage[0])) : Optional.empty();
        Map<String, List<Meant>> byMeaning = meant(text, scope, among);
        List<String> closest = new ArrayList<>(byMeaning.keySet());
        closest.sort(Comparator.comparing((String video) -> byMeaning.get(video).getFirst().likeness()).reversed());

        Map<String, Double> score = new LinkedHashMap<>();
        for (List<String> ranking : List.of(byWords, closest)) {
            for (int place = 0; place < ranking.size(); place++) {
                score.merge(ranking.get(place), 1.0 / (RANK + place + 1), Double::sum);
            }
        }
        List<String> videos = new ArrayList<>(score.keySet());
        videos.sort(Comparator.comparing((String video) -> score.get(video)).reversed());
        return new Found(videos, words, Set.copyOf(byWords), byMeaning);
    }

    /** The passages whose vectors lie closest to the search's, by video, closest first. */
    private Map<String, List<Meant>> meant(String text, Library.Scope scope, Set<String> among) {
        String plain = text.replace('"', ' ').replace('\u201c', ' ').replace('\u201d', ' ').strip();
        if (embedder.isEmpty() || plain.isEmpty() || scope == Library.Scope.TITLE || scope == Library.Scope.TITLE_CREATOR) {
            return Map.of();
        }
        float[] query = embedder.get().query(plain);
        float least = embedder.get().least();
        Map<Meant, String> videoOf = new HashMap<>();
        synchronized (this) {
            for (String video : among) {
                for (Text candidate : texts.getOrDefault(video, List.of())) {
                    float[][] its = vectors.get(candidate.id());
                    if (its == null || scope == (candidate.summary() ? Library.Scope.TRANSCRIPT : Library.Scope.SUMMARY)) {
                        continue;
                    }
                    for (int p = 0; p < its.length; p++) {
                        float likeness = VectorUtil.dotProduct(query, its[p]);
                        if (likeness >= least) {
                            videoOf.put(new Meant(candidate, p, likeness), video);
                        }
                    }
                }
            }
        }
        List<Meant> closest = new ArrayList<>(videoOf.keySet());
        closest.sort(Comparator.comparing(Meant::likeness).reversed());
        Map<String, List<Meant>> out = new HashMap<>();
        for (Meant m : closest.subList(0, Math.min(MOST_BY_MEANING, closest.size()))) {
            if (m.likeness() >= closest.getFirst().likeness() - NEAR_THE_CLOSEST) {
                out.computeIfAbsent(videoOf.get(m), v -> new ArrayList<>()).add(m);
            }
        }
        return out;
    }

    /**
     * The places in one found video to show, a handful in all, surest first: the passages that hold
     * every word of the search; then those the model finds closest to its meaning; then the passages that
     * hold some of the words, if they answer the search half as well as the best passage of any video,
     * which those holding only its commonest words do not.
     */
    List<Spot> spots(Found found, String video) {
        Map<String, Text> own = new HashMap<>();
        synchronized (this) {
            texts.getOrDefault(video, List.of()).forEach(text -> own.put(text.id(), text));
        }
        Optional<Words> words = found.words().filter(w -> found.byWords().contains(video));
        Map<String, Pick> picks = new LinkedHashMap<>();
        words.ifPresent(w -> holding(w.every(), 0, w, video, own).forEach(pick -> picks.put(pick.key(), pick)));
        found.byMeaning().getOrDefault(video, List.of()).stream().limit(SPOTS_BY_MEANING)
                .map(m -> new Pick(m.text(), m.passage(), List.of(), true)).forEach(pick -> picks.putIfAbsent(pick.key(), pick));
        // A passage found by meaning that also holds some of the words is shown where it stood, with them marked.
        words.ifPresent(w -> holding(w.some(), w.bestPassage() / 2, w, video, own)
                .forEach(pick -> picks.merge(pick.key(), pick, (was, now) -> now)));
        return picks.values().stream().limit(SPOTS).map(Index::spot).toList();
    }

    /**
     * The passages of a video that answer a query of words at least so well, best first, each with the
     * places marked where any word of the search is.
     */
    private List<Pick> holding(Query query, float least, Words words, String video, Map<String, Text> own) {
        Query here = new BooleanQuery.Builder().add(query, Occur.MUST)
                .add(new TermQuery(new Term("kind", "passage")), Occur.FILTER)
                .add(new TermQuery(new Term("v", video)), Occur.FILTER).build();
        List<Pick> picks = new ArrayList<>();
        searching(searcher -> {
            ScoreDoc[] best = searcher.search(here, SPOTS).scoreDocs;
            Weight weight = searcher.createWeight(searcher.rewrite(words.some()), ScoreMode.COMPLETE_NO_SCORES, 1);
            for (int place = 0; place < best.length && best[place].score >= least; place++) {
                Document passage = searcher.storedFields().document(best[place].doc);
                Text text = own.get(passage.get("t"));
                if (text != null) {
                    picks.add(new Pick(text, passage.getField("n").numericValue().intValue(),
                            marks(searcher, weight, best[place].doc), false));
                }
            }
        });
        return picks;
    }

    /** Where in a passage document the words of the search were found, as ranges of its text. */
    private static List<int[]> marks(IndexSearcher searcher, Weight weight, int document) throws IOException {
        List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();
        LeafReaderContext leaf = leaves.get(ReaderUtil.subIndex(document, leaves));
        Matches matches = weight.matches(leaf, document - leaf.docBase);
        List<int[]> found = new ArrayList<>();
        if (matches != null) {
            for (String field : matches) {
                MatchesIterator each = matches.getMatches(field);
                while (each != null && each.next()) {
                    if (each.startOffset() >= 0) {
                        found.add(new int[] {each.startOffset(), each.endOffset()});
                    }
                }
            }
        }
        found.sort(Comparator.comparing((int[] range) -> range[0]));
        List<int[]> merged = new ArrayList<>();
        for (int[] range : found) {
            if (!merged.isEmpty() && range[0] <= merged.getLast()[1]) {
                merged.getLast()[1] = Math.max(merged.getLast()[1], range[1]);
            } else {
                merged.add(range);
            }
        }
        return merged;
    }

    /**
     * A pick as it is shown: a long passage is cut to the part around the first word found, at whole
     * words. One found by meaning alone is shown whole, for it is the whole of it that was found.
     */
    private static Spot spot(Pick pick) {
        String whole = pick.text().passages().get(pick.passage());
        int first = pick.marks().isEmpty() ? 0 : pick.marks().getFirst()[0];
        int from = 0;
        int to = whole.length();
        if (whole.length() > SNIPPET_CHARS && !pick.marks().isEmpty()) {
            if (first > SNIPPET_CHARS / 4) {
                from = Math.min(first, whole.indexOf(' ', first - SNIPPET_CHARS / 4) + 1);
            }
            if (from + SNIPPET_CHARS < whole.length()) {
                to = Math.max(whole.lastIndexOf(' ', from + SNIPPET_CHARS), from + 1);
            }
        }
        int cutFrom = from;
        int cutTo = to;
        int shift = (from > 0 ? 1 : 0) - from;
        List<int[]> marks = pick.marks().stream().filter(range -> range[0] >= cutFrom && range[1] <= cutTo)
                .map(range -> new int[] {range[0] + shift, range[1] + shift}).toList();
        String shown = (from > 0 ? "…" : "") + whole.substring(from, to) + (to < whole.length() ? "…" : "");
        return new Spot(pick.text().id(), pick.text().summary(), pick.passage(), first, shown, marks, pick.byMeaning());
    }

    private interface Search {
        void with(IndexSearcher searcher) throws IOException;
    }

    private void searching(Search search) {
        try {
            IndexSearcher searcher = searchers.acquire();
            try {
                search.with(searcher);
            } finally {
                searchers.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
