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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ytsum.Library.Query;
import ytsum.Library.Scope;
import ytsum.Library.Sort;

class LibraryTest {
    @TempDir
    Path dir;
    Library library;

    /** Tea summarized twice (3 and 20 January), knots once (10 January). Searched by words alone. */
    @BeforeEach
    void fill() {
        library = Samples.library(dir);
        fill(library);
    }

    private static void fill(Library library) {
        library.add(Samples.tea());
        library.add(Samples.knots());
        library.add(Samples.summary(Samples.id(1), Samples.TEA, "2026-01-03T10:00:00Z"));
        library.add(Samples.summary(Samples.id(2), Samples.KNOTS, "2026-01-10T10:00:00Z",
                "## Knots\n\n- The **bowline** never slips. [0:00]\n- A clove hitch is quick."));
        library.add(Samples.summary(Samples.id(3), Samples.TEA, "2026-01-20T10:00:00Z"));
    }

    private static Library.Page page(Library library, String text, Scope scope) {
        return library.history(new Query(text, scope, null, null, null, Sort.BEST), 0, 50);
    }

    private List<String> found(String text, Scope scope) {
        return ids(new Query(text, scope, null, null, null, Sort.BEST));
    }

    private List<String> ids(Query query) {
        return library.history(query, 0, 50).items().stream().map(i -> i.video().id()).toList();
    }

    private List<String> files(String folder) throws IOException {
        return files(dir, folder);
    }

    private static List<String> files(Path dir, String folder) throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve(folder))) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void keepsEverythingAcrossARestart() {
        Library again = Samples.library(dir);
        assertEquals(Samples.tea().video(), again.video(Samples.TEA).orElseThrow().video());
        assertEquals("Heat the water to ninety degrees.", again.video(Samples.TEA).orElseThrow().transcript().line(1));
        assertEquals(library.summary(Samples.id(3)), again.summary(Samples.id(3)));
        assertEquals(List.of(Samples.id(3), Samples.id(1)),
                again.summariesOf(Samples.TEA).stream().map(Library.Ref::id).toList());
        assertEquals(List.of(Samples.KNOTS), page(again, "bowline", Scope.ALL).items().stream().map(i -> i.video().id()).toList());
    }

    @Test
    void skipsAFileItCannotRead() throws IOException {
        Files.writeString(dir.resolve("summaries").resolve(Samples.id(9) + ".json"), "{ not json");
        Library again = Samples.library(dir);
        assertTrue(again.summary(Samples.id(9)).isEmpty());
        assertTrue(again.summary(Samples.id(1)).isPresent());
    }

    @Test
    void namesFilesOnlyFromIdsOfTheRightShape() {
        assertThrows(IllegalArgumentException.class,
                () -> library.add(Samples.summary("../../escape", Samples.TEA, "2026-01-01T00:00:00Z")));
        assertThrows(IllegalArgumentException.class, () -> library.add(Samples.video("../escape00", "t", "c", "x")));
        assertFalse(Library.summaryId("00000000-0000-0000-0000-00000000000g"));
    }

    @Test
    void listsNewestFirstWithEachVideosSummaries() {
        Library.Page page = page(library, "", Scope.ALL);
        assertEquals(List.of(Samples.TEA, Samples.KNOTS), page.items().stream().map(i -> i.video().id()).toList());
        assertEquals(List.of(Samples.id(3), Samples.id(1)),
                page.items().getFirst().summaries().stream().map(Library.Ref::id).toList());
        assertFalse(page.more());
    }

    @Test
    void findsEveryWordSomewhereInWhatTheScopeCovers() {
        assertEquals(List.of(Samples.TEA), found("OOLONG home", Scope.TITLE));
        assertEquals(List.of(), found("willow", Scope.TITLE));
        assertEquals(List.of(Samples.TEA), found("willow oolong", Scope.TITLE_CREATOR));
        assertEquals(List.of(), found("bowline", Scope.TITLE_CREATOR));
        assertEquals(List.of(Samples.KNOTS), found("bowline", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("slips", Scope.TRANSCRIPT));
        assertEquals(List.of(Samples.KNOTS), found("slips", Scope.SUMMARY));
        assertEquals(List.of(), found("fender", Scope.SUMMARY));
        // A creator, a phrase of the transcript and a word of a summary.
        assertEquals(List.of(Samples.KNOTS), found("harbor \"king of knots\" slips", Scope.ALL));
        assertEquals(List.of(), found("bowline oolong", Scope.ALL));
    }

    @Test
    void findsAWordInItsOtherFormsAPhraseExactlyAndTheStartOfAWordBeingTyped() {
        assertEquals(List.of(Samples.TEA), found("brewed steeping", Scope.TRANSCRIPT));
        // A word like "of" is not looked for, unless it is part of a phrase.
        assertEquals(List.of(Samples.TEA), found("the steeping of oolong", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("\"steeping of oolong\"", Scope.TRANSCRIPT));
        assertEquals(List.of(Samples.KNOTS), found("\"king of knots\"", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("\"knots of king\"", Scope.TRANSCRIPT));
        assertEquals(List.of(Samples.KNOTS), found("\u201cking of knots\u201d", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("\u201cknots of king\u201d", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("\"brewed oolong\"", Scope.TRANSCRIPT));
        assertEquals(List.of(Samples.KNOTS), found("king bowl", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("bowl king", Scope.TRANSCRIPT));
        assertEquals(List.of(), found("bowl ", Scope.TRANSCRIPT));
        // Text that would be a pattern or a query in other hands is only text here.
        assertEquals(List.of(), found(".*", Scope.ALL));
        assertEquals(List.of(), found("title:oolong OR *", Scope.ALL));
    }

    @Test
    void putsTheBestAnswerFirstUnlessAskedForAnotherOrder() {
        library.add(Samples.video("ccccccccccc", "Knots, knots and more knots", "Harbor Lines", "Every knot there is."));
        library.add(Samples.summary(Samples.id(4), "ccccccccccc", "2026-01-01T10:00:00Z"));
        assertEquals(List.of("ccccccccccc", Samples.KNOTS), found("knots", Scope.ALL));
        assertEquals(List.of(Samples.KNOTS, "ccccccccccc"),
                ids(new Query("knots", Scope.ALL, null, null, null, Sort.TIME)));
    }

    @Test
    void showsWhereTheWordsWereFoundAndWhen() {
        Library.Hit hit = page(library, "water \"three minutes\"", Scope.TRANSCRIPT).items().getFirst().hits().getFirst();
        assertEquals("Today we brew oolong tea. Heat the water to ninety degrees. Steep for three minutes then pour.", hit.text());
        assertEquals(List.of("water", "three minutes"), Samples.marked(hit));
        assertEquals(List.of(20, false), List.of(hit.seconds(), hit.meaning()));
        assertNull(hit.summary());

        Library.Hit inSummary = page(library, "slipped", Scope.ALL).items().getFirst().hits().getFirst();
        assertEquals("Knots The bowline never slips. [0:00] A clove hitch is quick.", inSummary.text());
        assertEquals(List.of("slips"), Samples.marked(inSummary));
        assertEquals(Samples.id(2), inSummary.summary());
        assertNull(inSummary.seconds());
        assertEquals(List.of(), page(library, "oolong", Scope.TITLE).items().getFirst().hits());
    }

    @Test
    void showsOnlyThePartOfALongPassageAroundTheWord() {
        String[] lines = new String[6];
        java.util.Arrays.fill(lines, "The water is still. ".repeat(10).strip());
        lines[1] = "Then a zeppelin drifts over the harbor mouth.";
        library.add(Samples.video("ddddddddddd", "A slow day", "Harbor Lines", lines));
        library.add(Samples.summary(Samples.id(5), "ddddddddddd", "2026-01-02T10:00:00Z"));
        Library.Hit hit = page(library, "zeppelin", Scope.TRANSCRIPT).items().getFirst().hits().getFirst();
        assertEquals(List.of("zeppelin"), Samples.marked(hit));
        assertEquals(20, hit.seconds());
        assertTrue(hit.text().startsWith("…") && hit.text().endsWith("…") && hit.text().length() <= 302, hit.text());
    }

    @Test
    void narrowsToACreatorAndToAPeriod() {
        String harbor = Samples.knots().video().channelId();
        assertEquals(List.of(Samples.KNOTS), ids(new Query("", Scope.TITLE, harbor, null, null, Sort.TIME)));
        assertEquals(List.of(), ids(new Query("oolong", Scope.ALL, harbor, null, null, Sort.BEST)));

        Instant from = Instant.parse("2026-01-05T00:00:00Z");
        Instant to = Instant.parse("2026-01-15T00:00:00Z");
        assertEquals(List.of(Samples.KNOTS), ids(new Query("", Scope.TITLE, null, from, to, Sort.TIME)));
        assertEquals(List.of(Samples.TEA, Samples.KNOTS), ids(new Query("", Scope.TITLE, null, from, null, Sort.TIME)));
        // Inside a period a video shows only the summaries made in it.
        Library.Page early = library.history(new Query("", Scope.TITLE, null, null, from, Sort.TIME), 0, 50);
        assertEquals(List.of(Samples.id(1)), early.items().getFirst().summaries().stream().map(Library.Ref::id).toList());
    }

    @Test
    void ordersByCreatorAndGivesTheListInPages() {
        Query byCreator = new Query("", Scope.TITLE, null, null, null, Sort.CREATOR);
        assertEquals(List.of(Samples.KNOTS, Samples.TEA), ids(byCreator));
        Library.Page first = library.history(byCreator, 0, 1);
        Library.Page second = library.history(byCreator, 1, 1);
        assertTrue(first.more());
        assertFalse(second.more());
        assertEquals(Samples.TEA, second.items().getFirst().video().id());
    }

    @Test
    void listsTheCreatorsOfSummarizedVideos() {
        library.add(Samples.video("ccccccccccc", "Never summarized", "Quiet Pines", "nothing"));
        assertEquals(List.of(new Library.Channel("UCharborlines", "Harbor Lines", 1),
                new Library.Channel("UCwillowkettle", "Willow Kettle", 1)), library.channels());
    }

    @Test
    void removesASummaryAndWithAVideosLastSummaryTheVideo() throws IOException {
        assertTrue(library.removeSummary(Samples.id(1)));
        assertFalse(library.removeSummary(Samples.id(1)));
        assertEquals(List.of(Samples.id(3)), library.summariesOf(Samples.TEA).stream().map(Library.Ref::id).toList());
        assertTrue(library.video(Samples.TEA).isPresent());

        assertTrue(library.removeSummary(Samples.id(2)));
        assertTrue(library.video(Samples.KNOTS).isEmpty());
        assertEquals(List.of(), found("bowline", Scope.ALL));
        assertFalse(library.add(Samples.summary(Samples.id(6), Samples.KNOTS, "2026-01-11T10:00:00Z")));
        assertEquals(List.of(Samples.TEA + ".json"), files("videos"));
        assertEquals(List.of(Samples.id(3) + ".json"), files("summaries"));

        Library again = Samples.library(dir);
        assertTrue(again.video(Samples.KNOTS).isEmpty() && again.summary(Samples.id(1)).isEmpty());
    }

    @Test
    void removesAVideoWithEverythingKeptOfIt() throws IOException {
        assertTrue(library.removeVideo(Samples.TEA));
        assertFalse(library.removeVideo(Samples.TEA));
        assertTrue(library.summary(Samples.id(1)).isEmpty() && library.summary(Samples.id(3)).isEmpty());
        assertEquals(List.of(Samples.KNOTS), found("", Scope.ALL));
        assertEquals(List.of(), found("oolong", Scope.ALL));
        assertEquals(List.of(Samples.KNOTS + ".json"), files("videos"));
        assertEquals(List.of(Samples.id(2) + ".json"), files("summaries"));
    }

    @Test
    void findsByMeaningWhatSharesNoWordWithTheSearch(@TempDir Path other) throws Exception {
        Samples.Topics topics = new Samples.Topics();
        Library meaning = Library.open(other, Optional.of(topics));
        fill(meaning);
        Samples.settle(meaning);

        Library.Page page = page(meaning, "a warm drink", Scope.ALL);
        assertEquals(List.of(Samples.TEA), page.items().stream().map(i -> i.video().id()).toList());
        Library.Hit hit = page.items().getFirst().hits().getFirst();
        assertEquals(List.of(0, true, List.of()), List.of(hit.seconds(), hit.meaning(), Samples.marked(hit)));
        assertEquals(0, page.reading());
        // Titles are searched by their words only.
        assertEquals(List.of(), page(meaning, "a warm drink", Scope.TITLE_CREATOR).items());
        // A summary can be what a search is about.
        Library.Hit rope = page(meaning, "rope", Scope.SUMMARY).items().getFirst().hits().getFirst();
        assertEquals(List.of(Samples.id(2), true), List.of(rope.summary(), rope.meaning()));

        // A video with the word and the meaning comes before one with the meaning alone.
        meaning.add(Samples.video("ccccccccccc", "Steeping", "Willow Kettle", "A warm drink for a cold day."));
        meaning.add(Samples.summary(Samples.id(4), "ccccccccccc", "2026-01-01T10:00:00Z"));
        Samples.settle(meaning);
        Library.Page both = page(meaning, "warm drink", Scope.ALL);
        assertEquals(List.of("ccccccccccc", Samples.TEA), both.items().stream().map(i -> i.video().id()).toList());
        assertEquals(List.of(List.of("warm", "drink"), false), List.of(Samples.marked(both.items().getFirst().hits().getFirst()),
                both.items().getFirst().hits().getFirst().meaning()));
    }

    @Test
    void showsTheSurestPassagesOfAVideoFirst(@TempDir Path other) throws Exception {
        Library meaning = Library.open(other, Optional.of(new Samples.Topics()));
        // Each line is long enough to be a passage of its own.
        String[] lines = Stream.of("The harbor pilot reads the tide for every knot of speed.", "Lunch is served below.",
                "The harbor tide turns at noon.", "A bowline holds fast.")
                .map(line -> line + " And so on.".repeat(23)).toArray(String[]::new);
        meaning.add(Samples.video("eeeeeeeeeee", "A day on the water", "Harbor Lines", lines));
        meaning.add(Samples.summary(Samples.id(6), "eeeeeeeeeee", "2026-01-02T10:00:00Z"));
        Samples.settle(meaning);

        List<Library.Hit> hits = page(meaning, "harbor tide knot", Scope.TRANSCRIPT).items().getFirst().hits();
        // Every word, then the meaning alone, then some of the words.
        assertEquals(List.of(0, 60, 40), hits.stream().map(Library.Hit::seconds).toList());
        assertEquals(List.of(List.of("harbor", "tide", "knot"), List.of(), List.of("harbor", "tide")),
                hits.stream().map(Samples::marked).toList());
        assertEquals(List.of(false, true, false), hits.stream().map(Library.Hit::meaning).toList());
        // What was found by meaning alone is shown whole.
        assertEquals(lines[3], hits.get(1).text());
    }

    @Test
    void keepsTheVectorsItMadeAndDropsThoseOfWhatIsRemoved(@TempDir Path other) throws Exception {
        Samples.Topics topics = new Samples.Topics();
        Library meaning = Library.open(other, Optional.of(topics));
        fill(meaning);
        Samples.settle(meaning);
        List<String> all = List.of(Samples.id(1) + ".vec", Samples.id(2) + ".vec", Samples.id(3) + ".vec",
                Samples.TEA + ".vec", Samples.KNOTS + ".vec");
        assertEquals(all, files(other, "vectors"));
        assertEquals(5, topics.passages.get());

        Samples.Topics again = new Samples.Topics();
        Library reopened = Library.open(other, Optional.of(again));
        Samples.settle(reopened);
        assertEquals(0, again.passages.get(), "kept vectors are not made again");
        assertEquals(List.of(Samples.KNOTS), page(reopened, "sailor", Scope.ALL).items().stream().map(i -> i.video().id()).toList());

        // Kept vectors answer for the passages they were made from, and for no others.
        Json.MAPPER.writeValue(other.resolve("summaries/" + Samples.id(3) + ".json").toFile(),
                Samples.summary(Samples.id(3), Samples.TEA, "2026-01-20T10:00:00Z", "Another summary. [0:40]"));
        again = new Samples.Topics();
        reopened = Library.open(other, Optional.of(again));
        Samples.settle(reopened);
        assertEquals(1, again.passages.get());

        reopened.removeSummary(Samples.id(1));
        reopened.removeVideo(Samples.KNOTS);
        assertEquals(List.of(Samples.id(3) + ".vec", Samples.TEA + ".vec"), files(other, "vectors"));
        assertEquals(List.of(), page(reopened, "sailor", Scope.ALL).items());
    }
}
