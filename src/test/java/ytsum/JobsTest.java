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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobsTest {
    @TempDir
    Path dir;

    private static final Jobs.Request ASK = new Jobs.Request(Samples.TEA, "sonnet", "low", "brief", "How hot?");
    private static final List<String> MODELS = List.of("opus", "sonnet", "haiku");

    /** Waits for the summary to be kept or to fail; a failure is given back as its state. */
    private static Optional<Jobs.State> finish(Jobs jobs, Library library, String id) throws InterruptedException {
        for (int i = 0; i < 2000; i++) {
            Optional<Jobs.State> state = jobs.state(id);
            if (state.isEmpty() && library.summary(id).isPresent()) {
                return Optional.empty();
            }
            if (state.isPresent() && state.get().phase() == Jobs.Phase.FAILED) {
                return state;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("the summary never finished");
    }

    @Test
    void fetchesOnceAsksClaudeAndKeepsTheSummary() throws InterruptedException {
        Library library = Samples.library(dir);
        Samples.Source source = new Samples.Source(Samples.tea());
        Samples.Writer writer = new Samples.Writer("Ninety degrees. [0:20]");
        Jobs jobs = new Jobs(library, source, writer, MODELS);

        String first = jobs.start(ASK);
        assertTrue(finish(jobs, library, first).isEmpty());
        String second = jobs.start(ASK);
        assertTrue(finish(jobs, library, second).isEmpty());

        Summary kept = library.summary(first).orElseThrow();
        assertEquals(List.of(Samples.TEA, "sonnet", "low", "brief", "How hot?", "Ninety degrees. [0:20]"),
                List.of(kept.videoId(), kept.model(), kept.effort(), kept.verbosity(), kept.request(), kept.text()));
        assertEquals(List.of(Samples.TEA), source.asked, "a video that is kept is not fetched again");

        String prompt = writer.prompts.getFirst();
        assertTrue(prompt.startsWith("sonnet/low\nTitle: Brewing oolong at home\nChannel: Willow Kettle\n"), prompt);
        assertTrue(prompt.contains("Length of summary wanted. Brief:"), prompt);
        assertTrue(prompt.contains("The viewer's own request:\nHow hot?\n"), prompt);
        assertTrue(prompt.endsWith("<transcript>\n[0:00] Today we brew oolong tea.\n"
                + "[0:20] Heat the water to ninety degrees.\n[0:40] Steep for three minutes then pour.\n</transcript>\n"),
                prompt);
    }

    @Test
    void aVideoWithoutCaptionsFailsWithTheReason() throws InterruptedException {
        Library library = Samples.library(dir);
        Jobs jobs = new Jobs(library, new Samples.Source(), new Samples.Writer("unused"), MODELS);
        Jobs.State failed = finish(jobs, library, jobs.start(ASK)).orElseThrow();
        assertEquals("This video has no captions, so there is nothing to summarize.", failed.error());
        assertTrue(library.video(Samples.TEA).isEmpty());
    }

    @Test
    void whenClaudeFailsTheVideoIsKeptAndTheSummaryIsNot() throws InterruptedException {
        Library library = Samples.library(dir);
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), new Samples.Writer(null), MODELS);
        String id = jobs.start(ASK);
        Jobs.State failed = finish(jobs, library, id).orElseThrow();
        assertEquals("Claude gave no answer.", failed.error());
        assertEquals("Brewing oolong at home", failed.video().title());
        assertTrue(library.video(Samples.TEA).isPresent());
        assertTrue(library.summary(id).isEmpty());
    }

    @Test
    void aSummaryOfAVideoRemovedMeanwhileIsNotKept() throws InterruptedException {
        Library library = Samples.library(dir);
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), (model, effort, prompt, soFar) -> {
            library.removeVideo(Samples.TEA);
            return new Assistant.Answer("Written too late.", model, List.of());
        }, MODELS);
        String id = jobs.start(ASK);
        Jobs.State failed = finish(jobs, library, id).orElseThrow();
        assertEquals("The video was removed while its summary was being written.", failed.error());
        assertTrue(library.summary(id).isEmpty());
    }

    @Test
    void whenAModelDeclinesTheOthersAreAskedInTurnAndTheSummarySaysSo() throws InterruptedException {
        Library library = Samples.library(dir);
        Samples.Writer writer = new Samples.Writer("Ninety degrees. [0:20]");
        writer.declines.putAll(Map.of("sonnet", "cyber", "opus", ""));
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), writer, MODELS);

        String id = jobs.start(ASK);
        assertTrue(finish(jobs, library, id).isEmpty());

        Summary kept = library.summary(id).orElseThrow();
        assertEquals(List.of("haiku", "low", "Ninety degrees. [0:20]"), List.of(kept.model(), kept.effort(), kept.text()));
        assertEquals("sonnet declined to summarize this video (cyber): “Declined by sonnet.” "
                + "opus declined to summarize this video: “Declined by opus.” "
                + "haiku wrote this summary instead.", kept.note());
        assertEquals(List.of("sonnet/low", "opus/low", "haiku/low"),
                writer.prompts.stream().map(p -> p.substring(0, p.indexOf('\n'))).toList());
    }

    /** The claude program's own turn to another model, which need not be one this app offers. */
    @Test
    void aSummaryTheProgramHadAnotherModelWriteSaysSo() throws InterruptedException {
        Library library = Samples.library(dir);
        Samples.Writer writer = new Samples.Writer("Ninety degrees. [0:20]");
        writer.fallsBack.put("sonnet", "claude-sonnet-5");
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), writer, MODELS);

        String id = jobs.start(ASK);
        assertTrue(finish(jobs, library, id).isEmpty());

        Summary kept = library.summary(id).orElseThrow();
        assertEquals(List.of("claude-sonnet-5", "Ninety degrees. [0:20]", "sonnet declined to summarize this video "
                + "(cyber): “Declined by sonnet.” claude-sonnet-5 wrote this summary instead."),
                List.of(kept.model(), kept.text(), kept.note()));
        assertEquals(1, writer.prompts.size());
    }

    @Test
    void whenNoModelWillWriteItTheFailureSaysWhoDeclined() throws InterruptedException {
        Library library = Samples.library(dir);
        Samples.Writer writer = new Samples.Writer("unwritten");
        writer.declines.putAll(Map.of("sonnet", "bio", "opus", "bio", "haiku", "bio"));
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), writer, MODELS);
        String all = finish(jobs, library, jobs.start(ASK)).orElseThrow().error();
        assertTrue(all.startsWith("sonnet declined to summarize this video (bio): “Declined by sonnet.” opus declined"), all);
        assertTrue(all.endsWith("haiku declined to summarize this video (bio): “Declined by haiku.” "
                + "No other model is left to ask."), all);

        // A request for Claude's reasoning is refused by every model alike, so no other is asked.
        writer.prompts.clear();
        writer.declines.put("sonnet", "reasoning_extraction");
        String asked = finish(jobs, library, jobs.start(ASK)).orElseThrow().error();
        assertTrue(asked.endsWith("rather than for Claude's reasoning word for word."), asked);
        assertEquals(1, writer.prompts.size());
    }

    /** Waiting and asking another model are both reasonable, so the choice is left to the user. */
    @Test
    void atAUsageLimitNoOtherModelIsAskedAndTheFailureCarriesTheLimit() throws InterruptedException {
        Library library = Samples.library(dir);
        Assistant.Limit weekly = new Assistant.Limit("seven_day", Instant.parse("2026-12-25T15:00:00Z"));
        List<String> asked = new ArrayList<>();
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea()), (model, effort, prompt, soFar) -> {
            asked.add(model);
            throw new Assistant.Limited("Claude's usage limit was reached. It resets on Friday.", weekly);
        }, MODELS);
        Jobs.State failed = finish(jobs, library, jobs.start(ASK)).orElseThrow();
        assertEquals("Claude's usage limit was reached. It resets on Friday.", failed.error());
        assertEquals(weekly, failed.limit());
        assertEquals(List.of("sonnet"), asked);
    }
}
