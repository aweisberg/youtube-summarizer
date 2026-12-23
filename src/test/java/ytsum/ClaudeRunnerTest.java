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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The summarizer's end and the runner's end of the line between them, with a stand-in for Claude behind the runner. */
class ClaudeRunnerTest {
    private static final String ANSWER = "Tea is hot, and “steeped” four minutes.\nThen it is poured.";

    private final List<AutoCloseable> open = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable one : open) {
            one.close();
        }
    }

    private ClaudeLink link(Duration hold, Duration patience) throws IOException {
        ClaudeLink link = ClaudeLink.listen(0, hold, patience, Duration.ofMillis(800));
        open.add(link);
        return link;
    }

    private void runner(int port, Assistant claude) {
        open.add(ClaudeRunner.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), claude,
                Duration.ofMillis(100)));
    }

    private static String failure(Assistant asked) {
        return assertThrows(Assistant.Failed.class, () -> asked.ask("opus", "high", "PROMPT", s -> {})).getMessage();
    }

    @Test
    void carriesTheQuestionToTheRunnerAndTheAnswerBackAsItGrows() throws Exception {
        Samples.Writer claude = new Samples.Writer(ANSWER);
        // A hold this short makes the runner come again several times before it is asked.
        ClaudeLink link = link(Duration.ofMillis(50), Duration.ofSeconds(10));
        runner(link.port(), claude);
        Thread.sleep(300);
        List<String> grew = new ArrayList<>();

        assertEquals(new Assistant.Answer(ANSWER, "opus", List.of()), link.ask("opus", "high", "PROMPT\nwith two lines", grew::add));
        assertEquals(ANSWER, link.ask("haiku", "low", "again", s -> {}).text());

        assertEquals(List.of("opus/high\nPROMPT\nwith two lines", "haiku/low\nagain"), claude.prompts);
        assertEquals(List.of(ANSWER.substring(0, ANSWER.length() / 2), ANSWER), grew);
    }

    @Test
    void saysWhyThereIsNoAnswer() throws Exception {
        ClaudeLink alone = link(Duration.ofSeconds(5), Duration.ofMillis(200));
        assertTrue(failure(alone).startsWith("The Claude runner is not connected"));

        ClaudeLink link = link(Duration.ofSeconds(5), Duration.ofSeconds(10));
        runner(link.port(), new Samples.Writer(null));
        assertEquals("Claude gave no answer.", failure(link));

        Assistant.Limit weekly = new Assistant.Limit("seven_day", Instant.ofEpochSecond(1798063200));
        ClaudeLink atLimit = link(Duration.ofSeconds(5), Duration.ofSeconds(10));
        runner(atLimit.port(), (model, effort, prompt, soFar) -> {
            throw new Assistant.Limited("Claude's usage limit was reached. It resets on Friday.", weekly);
        });
        Assistant.Limited limited = assertThrows(Assistant.Limited.class,
                () -> atLimit.ask("opus", "high", "PROMPT", s -> {}));
        assertEquals(List.of("Claude's usage limit was reached. It resets on Friday.", weekly),
                List.of(limited.getMessage(), limited.limit));

        Samples.Writer refusing = new Samples.Writer(ANSWER);
        refusing.declines.put("opus", "cyber");
        refusing.fallsBack.put("fable", "claude-opus-4-8");
        ClaudeLink other = link(Duration.ofSeconds(5), Duration.ofSeconds(10));
        runner(other.port(), refusing);
        List<String> grew = new ArrayList<>();
        Assistant.Declined declined = assertThrows(Assistant.Declined.class,
                () -> other.ask("opus", "high", "PROMPT", grew::add));
        assertEquals(List.of(new Assistant.Refusal("opus", "cyber", "Declined by opus.")), declined.refusals);
        assertEquals(List.of(ANSWER.substring(0, ANSWER.length() / 2), ""), grew, "what a model that declined wrote is dropped");
        assertEquals(new Assistant.Answer(ANSWER, "claude-opus-4-8",
                List.of(new Assistant.Refusal("fable", "cyber", "Declined by fable."))),
                other.ask("fable", "high", "PROMPT", s -> {}));
    }

    /** What the runner does with what a summarizer that had been taken over might send it. */
    @Test
    void theRunnerAsksClaudeNothingThatTheSummarizerWouldNotSend() throws Exception {
        Samples.Writer claude = new Samples.Writer("unasked");
        try (ServerSocket summarizer = new ServerSocket(0)) {
            runner(summarizer.getLocalPort(), claude);
            for (String sent : List.of(
                    // A model name is an argument of the claude program: it never starts with a dash.
                    "{\"model\":\"--tools=Bash\",\"effort\":\"high\",\"prompt\":\"P\"}",
                    "{\"model\":\"opus\",\"effort\":\"utmost\",\"prompt\":\"P\"}",
                    "{\"model\":\"opus\",\"effort\":\"high\"}",
                    "{\"model\":[\"opus\"],\"effort\":\"high\",\"prompt\":{\"a\":1}}",
                    "[\"opus\",\"high\",\"P\"]",
                    "not json")) {
                try (Socket runner = summarizer.accept()) {
                    runner.setSoTimeout(10_000);
                    Iterator<JsonNode> said = ClaudeRunner.messages(runner.getInputStream());
                    assertTrue(said.next().has("runner"));
                    runner.getOutputStream().write(sent.getBytes(StandardCharsets.UTF_8));
                    runner.shutdownOutput();
                    // Refused: the runner says nothing and closes.
                    assertFalse(said.hasNext(), sent);
                }
            }
        }
        assertEquals(List.of(), claude.prompts);
    }

    /** What the summarizer does with a runner that is not one, or that goes wrong. */
    @Test
    void theSummarizerTakesOnlyAnAnswerFromTheRunner() throws Exception {
        ClaudeLink link = link(Duration.ofSeconds(5), Duration.ofMillis(300));
        try (Socket stranger = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
            stranger.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            stranger.setSoTimeout(10_000);
            assertEquals(-1, stranger.getInputStream().read());
        }
        // A runner that takes the question, begins an answer and breaks off in the middle of a message.
        Socket broken = new Socket(InetAddress.getLoopbackAddress(), link.port());
        open.add(broken);
        ClaudeRunner.send(broken.getOutputStream(), ClaudeRunner.HELLO);
        List<String> failures = new ArrayList<>();
        Thread asking = Thread.ofVirtual().start(() -> failures.add(failure(link)));
        assertTrue(ClaudeRunner.messages(broken.getInputStream()).next().has("prompt"));
        broken.getOutputStream().write("{\"more\":\"Tea \"}\n{\"more\":".getBytes(StandardCharsets.UTF_8));
        broken.shutdownOutput();
        asking.join();
        assertEquals(List.of("The Claude runner stopped before finishing its answer."), failures);
    }

    /** Each side notices within a few beats that the other has gone, however quiet Claude is being. */
    @Test
    void aSlowAnswerIsKeptAliveAndAnAbandonedOneStopsClaude() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        Assistant slow = (model, effort, prompt, soFar) -> {
            try {
                // Longer than the silence the summarizer allows, and without a word of the answer.
                Thread.sleep(prompt.equals("wanted") ? 1_500 : 60_000);
            } catch (InterruptedException e) {
                stopped.countDown();
                throw new Assistant.Failed("Interrupted while waiting for Claude.");
            }
            return new Assistant.Answer(ANSWER, model, List.of());
        };
        ClaudeLink link = link(Duration.ofSeconds(5), Duration.ofSeconds(10));
        runner(link.port(), slow);
        assertEquals(ANSWER, link.ask("opus", "high", "wanted", s -> {}).text());

        try (ServerSocket summarizer = new ServerSocket(0)) {
            runner(summarizer.getLocalPort(), slow);
            try (Socket leaving = summarizer.accept()) {
                ClaudeRunner.send(leaving.getOutputStream(), Map.of("model", "opus", "effort", "high", "prompt", "unwanted"));
                Thread.sleep(300);
            }
            assertTrue(stopped.await(10, TimeUnit.SECONDS), "Claude was left running for a summarizer that had gone");
        }
    }

    /** A question no runner will take, or that breaks every runner, is not asked for ever. */
    @Test
    void aQuestionIsHandedToASecondConnectionOnceAndNoFurther() throws Exception {
        ClaudeLink link = link(Duration.ofSeconds(5), Duration.ofSeconds(2));
        List<String> failures = new ArrayList<>();
        Thread asking = Thread.ofVirtual().start(() -> failures.add(failure(link)));
        int taken = 0;
        while (asking.isAlive() && taken < 5) {
            try (Socket refusing = new Socket(InetAddress.getLoopbackAddress(), link.port())) {
                refusing.setSoTimeout(1_000);
                ClaudeRunner.send(refusing.getOutputStream(), ClaudeRunner.HELLO);
                if (ClaudeRunner.messages(refusing.getInputStream()).next().has("prompt")) {
                    taken++;
                }
            } catch (RuntimeException e) {
                // Nothing was asked of this connection within the second.
            }
        }
        asking.join(10_000);
        assertEquals(2, taken);
        assertEquals(List.of("The Claude runner did not answer."), failures);
    }
}
