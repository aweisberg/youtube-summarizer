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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The claude program is stood in for by a script that prints what the real one prints. */
class ClaudeTest {
    @TempDir
    Path dir;

    private static final String INIT = "{\"type\":\"system\",\"subtype\":\"init\",\"tools\":%s,\"mcp_servers\":%s}";
    private static final String DELTA =
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"%s\"}}}";

    /** A claude that records its arguments, environment and input, then prints {@code lines}. */
    private Claude claude(Duration atMost, String... lines) throws IOException {
        StringBuilder body = new StringBuilder("printf '%s\\n' \"$@\" > args.txt\nenv > env.txt\ncat > input.txt\n");
        for (String line : lines) {
            body.append(line.startsWith("!") ? line.substring(1) : "echo '" + line + "'").append('\n');
        }
        Path token = Files.writeString(dir.resolve("token"), "secret-token\n");
        return new Claude(Samples.script(dir, "claude", body.toString()), dir.resolve("work"), "/usr/bin:/bin",
                Optional.of(token), atMost);
    }

    private static String failure(Claude claude) {
        return assertThrows(Assistant.Failed.class, () -> claude.ask("opus", "high", "PROMPT", s -> {}))
                .getMessage();
    }

    @Test
    void runsTextOnlyAndStreamsTheAnswer() throws Exception {
        Claude claude = claude(Duration.ofSeconds(20), INIT.formatted("[]", "[]"),
                "{\"type\":\"system\",\"subtype\":\"status\"}", DELTA.formatted("Tea "), DELTA.formatted("is hot."),
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"Tea is hot.\"}");
        List<String> grew = new ArrayList<>();

        assertEquals(new Assistant.Answer("Tea is hot.", "", List.of()), claude.ask("opus", "high", "PROMPT", grew::add));
        assertEquals(List.of("Tea ", "Tea is hot."), grew);

        Path work = dir.resolve("work");
        assertEquals("PROMPT", Files.readString(work.resolve("input.txt")));
        assertEquals(String.join("\n", "--print", "--tools", "", "--strict-mcp-config", "--disable-slash-commands",
                "--setting-sources", "", "--settings", "{\"switchModelsOnFlag\":true}", "--no-session-persistence",
                "--model", "opus", "--effort", "high",
                "--system-prompt", Prompts.SYSTEM, "--output-format", "stream-json", "--verbose",
                "--include-partial-messages", ""), Files.readString(work.resolve("args.txt")));
        List<String> env = Files.readAllLines(work.resolve("env.txt")).stream()
                .map(l -> l.substring(0, l.indexOf('='))).filter(n -> !List.of("PWD", "SHLVL", "_").contains(n))
                .sorted().toList();
        assertEquals(List.of("CLAUDE_CODE_OAUTH_TOKEN", "HOME", "LANG", "PATH", "USER"), env);
    }

    @Test
    void stopsAProgramThatStartedWithTools() throws Exception {
        String offered = failure(claude(Duration.ofSeconds(20), INIT.formatted("[\"Bash\"]", "[]"),
                "!exec sleep 30"));
        assertTrue(offered.startsWith("The claude program started with tools available"), offered);

        String connected = failure(claude(Duration.ofSeconds(20), INIT.formatted("[]", "[{\"name\":\"mail\"}]")));
        assertTrue(connected.startsWith("The claude program started with tools available"), connected);

        String unsaid = failure(claude(Duration.ofSeconds(20), DELTA.formatted("text before any init")));
        assertTrue(unsaid.startsWith("The claude program answered before saying what tools it had"), unsaid);
    }

    @Test
    void reportsAProblemAndAProgramThatSaysNothing() throws Exception {
        assertEquals("Claude reported a problem: Not logged in", failure(claude(Duration.ofSeconds(20),
                INIT.formatted("[]", "[]"),
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"result\":\"Not logged in\"}")));
        assertEquals("Claude gave no answer: boom",
                failure(claude(Duration.ofSeconds(20), INIT.formatted("[]", "[]"), "!echo boom >&2", "!exit 3")));
    }

    private static final String START = "{\"type\":\"stream_event\",\"event\":{\"type\":\"message_start\",\"message\":{\"model\":\"%s\"}}}";
    private static final String END = "{\"type\":\"stream_event\",\"event\":{\"type\":\"message_delta\",\"delta\":"
            + "{\"stop_reason\":\"%s\",\"stop_details\":%s}}}";
    private static final String CYBER = "{\"type\":\"refusal\",\"category\":\"cyber\",\"explanation\":\"It could enable harm.\"}";
    private static final String RESULT = "{\"type\":\"result\",\"is_error\":false,\"stop_reason\":\"%s\",\"result\":\"%s\"}";

    /** The program's own retry on another model: what the first wrote is dropped, and the answer says who wrote it. */
    @Test
    void readsWhoDeclinedAndWhoWroteTheAnswer() throws Exception {
        List<String> grew = new ArrayList<>();
        Assistant.Answer retried = claude(Duration.ofSeconds(20), INIT.formatted("[]", "[]"),
                START.formatted("claude-fable-5-2"), DELTA.formatted("Half a"), END.formatted("refusal", CYBER),
                "{\"type\":\"system\",\"subtype\":\"model_refusal_fallback\"}",
                START.formatted("claude-opus-4-8"), DELTA.formatted("Tea is hot."), END.formatted("end_turn", "null"),
                RESULT.formatted("end_turn", "Tea is hot.")).ask("fable", "high", "PROMPT", grew::add);
        assertEquals(new Assistant.Answer("Tea is hot.", "claude-opus-4-8",
                List.of(new Assistant.Refusal("claude-fable-5-2", "cyber", "It could enable harm."))), retried);
        assertEquals(List.of("Half a", "", "Tea is hot."), grew);

        // Within one reply, the model that takes over goes on from the text that is there.
        Assistant.Answer handedOver = claude(Duration.ofSeconds(20), INIT.formatted("[]", "[]"),
                START.formatted("claude-opus-5-5"), DELTA.formatted("Tea "),
                "{\"type\":\"stream_event\",\"event\":{\"type\":\"content_block_start\",\"content_block\":{\"type\":\"fallback\","
                        + "\"from\":{\"model\":\"claude-opus-5-5\"},\"to\":{\"model\":\"claude-opus-5\"},"
                        + "\"trigger\":{\"type\":\"refusal\",\"category\":\"bio\"}}}}",
                DELTA.formatted("is hot."), END.formatted("end_turn", "null"), RESULT.formatted("end_turn", "Tea is hot."))
                .ask("opus", "high", "PROMPT", s -> {});
        assertEquals(new Assistant.Answer("Tea is hot.", "claude-opus-5",
                List.of(new Assistant.Refusal("claude-opus-5-5", "bio", ""))), handedOver);
    }

    /** A refusal that no model answered after is told apart from an error and from an answer. */
    @Test
    void whenEveryModelTheProgramTriedDeclinesItSaysWhich() throws Exception {
        Assistant.Declined both = assertThrows(Assistant.Declined.class, () -> claude(Duration.ofSeconds(20),
                INIT.formatted("[]", "[]"), START.formatted("claude-fable-5-2"), END.formatted("refusal", CYBER),
                START.formatted("claude-opus-4-8"), DELTA.formatted("Tea "), END.formatted("refusal", "null"),
                RESULT.formatted("refusal", "Words that are not a summary.")).ask("fable", "high", "PROMPT", s -> {}));
        assertEquals(List.of(new Assistant.Refusal("claude-fable-5-2", "cyber", "It could enable harm."),
                new Assistant.Refusal("claude-opus-4-8", "", "")), both.refusals);

        Assistant.Declined unsaid = assertThrows(Assistant.Declined.class, () -> claude(Duration.ofSeconds(20),
                INIT.formatted("[]", "[]"), RESULT.formatted("refusal", "")).ask("opus", "high", "PROMPT", s -> {}));
        assertEquals(List.of(new Assistant.Refusal("", "", "")), unsaid.refusals);
    }

    /** A usage limit comes back whole, with when it lifts, and is no cue to do anything else. */
    @Test
    void saysWhichUsageLimitWasReachedAndWhenItLifts() throws Exception {
        String refused = "{\"type\":\"result\",\"is_error\":true,\"api_error_status\":429,"
                + "\"result\":\"You have hit your weekly limit.\\nIt resets on Friday.\"}";
        Assistant.Limited limited = assertThrows(Assistant.Limited.class, () -> claude(Duration.ofSeconds(20),
                INIT.formatted("[]", "[]"), "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"rejected\","
                        + "\"resetsAt\":1798063200,\"rateLimitType\":\"seven_day\"}}", refused)
                .ask("opus", "high", "PROMPT", s -> {}));
        assertEquals("Claude's usage limit was reached. You have hit your weekly limit.\nIt resets on Friday.",
                limited.getMessage());
        assertEquals(new Assistant.Limit("seven_day", Instant.ofEpochSecond(1798063200)), limited.limit);

        Assistant.Limited unsaid = assertThrows(Assistant.Limited.class, () -> claude(Duration.ofSeconds(20),
                INIT.formatted("[]", "[]"), "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed\","
                        + "\"resetsAt\":1798063200,\"rateLimitType\":\"five_hour\"}}", refused)
                .ask("opus", "high", "PROMPT", s -> {}));
        assertEquals(new Assistant.Limit("five_hour", null), unsaid.limit, "a time is given only for the limit that was hit");
    }

    @Test
    void stopsAProgramThatTakesTooLong() throws Exception {
        long began = System.nanoTime();
        String message = failure(claude(Duration.ofMillis(300), INIT.formatted("[]", "[]"), "!exec sleep 30"));
        assertEquals("Claude was stopped: it took longer than the 0 minutes a summary may take.", message);
        assertTrue(System.nanoTime() - began < 10_000_000_000L);
    }

    /** How whoever asked says that the answer is no longer wanted. */
    @Test
    void stopsTheProgramWhenTheAskingThreadIsInterrupted() throws Exception {
        Claude claude = claude(Duration.ofSeconds(60), INIT.formatted("[]", "[]"), "!exec sleep 30");
        List<String> failures = new ArrayList<>();
        Thread asking = Thread.ofVirtual().start(() -> failures.add(failure(claude)));
        Thread.sleep(500);
        asking.interrupt();
        asking.join(10_000);
        assertEquals(List.of("Interrupted while waiting for Claude."), failures);
    }
}
