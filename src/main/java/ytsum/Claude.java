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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Asks Claude by running the {@code claude} program in its text-only mode.
 *
 * <p>A transcript is text written by a stranger, and may be written to talk the model into doing something.
 * So the model is given nothing to do anything with: no built-in tools ({@code --tools ""}), no MCP servers
 * or account connectors ({@code --strict-mcp-config}), no skills or commands, and no settings files that
 * could add any. The program says what it started with before it answers, and {@link #ask} stops it unless
 * that list is empty; all that is left to the model is to write text.
 *
 * <p>When a model's safety checks decline a request, the program turns by itself to the model Anthropic
 * names for that kind of refusal, which may be one this app does not offer. That is left to it, and asked
 * for outright ({@code switchModelsOnFlag}); what is read here is who declined and who wrote the answer.
 */
public final class Claude implements Assistant {
    private static final System.Logger LOG = System.getLogger(Claude.class.getName());

    private final Path program;
    private final Path work;
    private final Map<String, String> env;
    private final Duration atMost;

    /** {@code work} is an empty folder for the program to start in; {@code tokenFile} holds a login token, if one is used. */
    public Claude(Path program, Path work, String path, Optional<Path> tokenFile, Duration atMost) {
        this.program = program;
        this.work = work;
        this.atMost = atMost;
        // USER is how the program finds its login in the macOS keychain; without it it says "Not logged in".
        Map<String, String> env = new HashMap<>(Map.of("PATH", path, "HOME", System.getProperty("user.home"),
                "USER", System.getProperty("user.name"), "LANG", "en_US.UTF-8"));
        tokenFile.ifPresent(file -> {
            try {
                env.put("CLAUDE_CODE_OAUTH_TOKEN", Files.readString(file).strip());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        this.env = Map.copyOf(env);
    }

    /** Interrupting the thread that asks stops the program, as running past the time it is given does. */
    @Override
    public Answer ask(String model, String effort, String prompt, Consumer<String> soFar) throws Failed {
        List<String> command = List.of(program.toString(), "--print",
                "--tools", "", "--strict-mcp-config", "--disable-slash-commands", "--setting-sources", "",
                "--settings", "{\"switchModelsOnFlag\":true}", "--no-session-persistence", "--model", model, "--effort", effort, "--system-prompt", Prompts.SYSTEM,
                "--output-format", "stream-json", "--verbose", "--include-partial-messages");
        Path errors = null;
        Process process = null;
        try {
            Files.createDirectories(work);
            errors = Files.createTempFile(work, "claude", ".err");
            process = Proc.builder(command, work, env).redirectError(errors.toFile()).start();
            Process running = process;
            Thread.ofVirtual().start(() -> {
                try (OutputStream in = running.getOutputStream()) {
                    in.write(prompt.getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    // The program ended before reading it all; its output says why.
                }
            });
            // Reading the program's output cannot be interrupted, so this watches for both ways of stopping it.
            Thread asking = Thread.currentThread();
            AtomicBoolean late = new AtomicBoolean();
            long ends = System.nanoTime() + atMost.toNanos();
            Thread.ofVirtual().start(() -> {
                boolean ended = false;
                try {
                    while (!(ended = running.waitFor(200, TimeUnit.MILLISECONDS)) && !asking.isInterrupted()) {
                        if (System.nanoTime() - ends > 0) {
                            late.set(true);
                            break;
                        }
                    }
                } catch (InterruptedException e) {
                    // Stop it all the same.
                }
                // Only a program still running: stopping one closes its output, read or not.
                if (!ended) {
                    running.destroyForcibly();
                }
            });
            Answer answer = read(process, soFar);
            if (answer == null) {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                process.waitFor();
                if (late.get()) {
                    LOG.log(System.Logger.Level.WARNING, "claude stopped after {0}: model={1} effort={2}",
                            atMost, model, effort);
                    throw new Failed("Claude was stopped: it took longer than the " + atMost.toMinutes()
                            + " minutes a summary may take.");
                }
                String said = Files.readString(errors).strip();
                LOG.log(System.Logger.Level.WARNING, "claude gave no answer: exit={0} stderr={1}",
                        process.exitValue(), said);
                throw new Failed("Claude gave no answer" + (said.isEmpty() ? "." : ": " + lastLine(said)));
            }
            return answer;
        } catch (IOException e) {
            throw new Failed("The claude program could not be run: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failed("Interrupted while waiting for Claude.");
        } finally {
            if (process != null) {
                process.destroyForcibly();
            }
            if (errors != null) {
                errors.toFile().delete();
            }
        }
    }

    /**
     * The final answer, or null when the output ended without one. The events of the API pass through the
     * program as they are: a refusal is a stop reason, and what its model wrote is to be thrown away; a
     * model that takes over within one reply is announced by a block of its own, and goes on from the text
     * already there.
     */
    private static Answer read(Process process, Consumer<String> soFar) throws IOException, Failed {
        StringBuilder text = new StringBuilder();
        List<Refusal> refusals = new ArrayList<>();
        Refusal last = null;
        String model = "";
        JsonNode limits = Json.MAPPER.missingNode();
        boolean textOnly = false;
        try (BufferedReader out = process.inputReader(StandardCharsets.UTF_8)) {
            for (String line = out.readLine(); line != null; line = out.readLine()) {
                JsonNode event;
                try {
                    event = Json.MAPPER.readTree(line);
                } catch (JacksonException e) {
                    continue;
                }
                String type = event.path("type").asString("");
                if (type.equals("system") && event.path("subtype").asString("").equals("init")) {
                    requireTextOnly(event, process);
                    textOnly = true;
                } else if (!textOnly && !type.equals("system")) {
                    process.destroyForcibly();
                    throw new Failed("The claude program answered before saying what tools it had; stopped it.");
                } else if (type.equals("stream_event")) {
                    JsonNode sent = event.path("event");
                    JsonNode delta = sent.path("delta");
                    JsonNode block = sent.path("content_block");
                    if (sent.path("type").asString("").equals("message_start")) {
                        // Another reply after a refusal is the program's retry on another model.
                        model = sent.path("message").path("model").asString(model);
                        if (last != null) {
                            refusals.add(last);
                            last = null;
                        }
                    } else if (block.path("type").asString("").equals("fallback")) {
                        refusals.add(new Refusal(block.path("from").path("model").asString(model),
                                block.path("trigger").path("category").asString(""), ""));
                        model = block.path("to").path("model").asString(model);
                    } else if (delta.path("stop_reason").asString("").equals("refusal")) {
                        last = refusal(model, delta);
                        text.setLength(0);
                        soFar.accept("");
                    } else if (delta.path("type").asString("").equals("text_delta")) {
                        text.append(delta.path("text").asString(""));
                        soFar.accept(text.toString());
                    }
                } else if (type.equals("rate_limit_event")) {
                    limits = event.path("rate_limit_info");
                } else if (type.equals("result")) {
                    if (last != null || event.path("stop_reason").asString("").equals("refusal")) {
                        refusals.add(last != null ? last : refusal(model, event));
                        LOG.log(System.Logger.Level.INFO, "claude declined: {0}", refusals);
                        throw new Declined(refusals);
                    }
                    String result = event.path("result").asString("");
                    boolean atLimit = limits.path("status").asString("").equals("rejected");
                    if (event.path("is_error").asBoolean(false)
                            && (atLimit || event.path("api_error_status").asInt(0) == 429)) {
                        // Said in full, with when the limit lifts: to wait or to ask another model is the user's call.
                        long resets = atLimit ? limits.path("resetsAt").asLong(0) : 0;
                        LOG.log(System.Logger.Level.WARNING, "claude at a usage limit: said={0} limits={1}", result, limits);
                        throw new Limited("Claude's usage limit was reached. " + result.strip(),
                                new Limit(limits.path("rateLimitType").asString(""),
                                        resets > 0 ? Instant.ofEpochSecond(resets) : null));
                    }
                    if (event.path("is_error").asBoolean(false) || result.isBlank()) {
                        throw new Failed("Claude reported a problem: "
                                + (result.isBlank() ? event.path("subtype").asString("no answer") : lastLine(result)));
                    }
                    return new Answer(result, model, refusals);
                }
            }
        }
        return null;
    }

    private static Refusal refusal(String model, JsonNode ended) {
        JsonNode details = ended.path("stop_details");
        return new Refusal(model, details.path("category").asString(""), details.path("explanation").asString(""));
    }

    /** The lock on the door: a model that was offered any tool or server is stopped before it can use one. */
    private static void requireTextOnly(JsonNode init, Process process) throws Failed {
        JsonNode tools = init.path("tools");
        JsonNode servers = init.path("mcp_servers");
        if (!tools.isArray() || !tools.isEmpty() || !servers.isArray() || !servers.isEmpty()) {
            process.destroyForcibly();
            LOG.log(System.Logger.Level.ERROR, "claude started with tools={0} mcp_servers={1}; stopped it",
                    tools, servers);
            throw new Failed("The claude program started with tools available, which this app never allows. "
                    + "Nothing was summarized.");
        }
    }

    private static String lastLine(String text) {
        String line = text.lines().reduce((a, b) -> b).orElse("");
        return line.length() > 300 ? line.substring(0, 300) : line;
    }
}
