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
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/**
 * The summarizer's end of the line to the {@link ClaudeRunner}, which holds the Claude login somewhere the
 * summarizer cannot read. The runner connects here and waits; a summary is asked of whichever connection
 * is waiting, and what comes back is text and nothing more. {@link ClaudeRunner} says what is sent.
 */
public final class ClaudeLink implements Assistant, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ClaudeLink.class.getName());

    /** {@code again} marks a question that one connection has already failed to answer. */
    private record Ask(String model, String effort, String prompt, Consumer<String> soFar,
            CompletableFuture<Answer> answer, boolean again) {}

    private final ServerSocket listening;
    private final SynchronousQueue<Ask> asked = new SynchronousQueue<>();
    private final Duration hold;
    private final Duration patience;
    private final Duration silence;

    private ClaudeLink(ServerSocket listening, Duration hold, Duration patience, Duration silence) {
        this.listening = listening;
        this.hold = hold;
        this.patience = patience;
        this.silence = silence;
    }

    /** Waits for the runner at {@code port}. How long an answer may take is the runner's to enforce. */
    public static ClaudeLink listen(int port) throws IOException {
        return listen(port, Duration.ofSeconds(25), Duration.ofSeconds(30), ClaudeRunner.BEAT.multipliedBy(6));
    }

    /**
     * A waiting runner is told to come again after {@code hold}, so that a dead connection is not kept; a
     * summary waits {@code patience} for a runner to ask; a runner that is answering and says nothing for
     * {@code silence} is given up.
     */
    static ClaudeLink listen(int port, Duration hold, Duration patience, Duration silence) throws IOException {
        ClaudeLink link = new ClaudeLink(new ServerSocket(port), hold, patience, silence);
        Thread.ofVirtual().name("claude-link").start(link::accept);
        return link;
    }

    public int port() {
        return listening.getLocalPort();
    }

    @Override
    public void close() throws IOException {
        listening.close();
    }

    @Override
    public Answer ask(String model, String effort, String prompt, Consumer<String> soFar) throws Failed {
        Ask ask = new Ask(model, effort, prompt, soFar, new CompletableFuture<>(), false);
        try {
            if (!asked.offer(ask, patience.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new Failed("The Claude runner is not connected, so nothing can be summarized. "
                        + "It runs on the machine that hosts the summarizer.");
            }
            return ask.answer().get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Failed failed ? failed : new Failed(String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failed("Interrupted while waiting for Claude.");
        }
    }

    private void accept() {
        try {
            while (true) {
                Socket socket = listening.accept();
                Thread.ofVirtual().start(() -> serve(socket));
            }
        } catch (SocketException e) {
            // Closed: nothing more to ask.
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "the runner's port stopped accepting", e);
        }
    }

    /** Whatever happens to the connection, a question it took is answered, failed, or handed on once. */
    private void serve(Socket socket) {
        Ask ask = null;
        boolean handedOn = false;
        String why = "The Claude runner did not answer.";
        try (socket) {
            socket.setSoTimeout(5_000);
            Iterator<JsonNode> in = ClaudeRunner.messages(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            if (!in.next().has("runner")) {
                return;
            }
            ask = asked.poll(hold.toMillis(), TimeUnit.MILLISECONDS);
            if (ask == null) {
                ClaudeRunner.send(out, ClaudeRunner.IDLE);
                return;
            }
            boolean began = false;
            try {
                socket.setSoTimeout((int) silence.toMillis());
                ClaudeRunner.send(out, Map.of("model", ask.model(), "effort", ask.effort(), "prompt", ask.prompt()));
                StringBuilder text = new StringBuilder();
                while (true) {
                    JsonNode said = in.next();
                    began = true;
                    if (said.has("answer")) {
                        ask.answer().complete(new Answer(said.path("answer").asString(""),
                                said.path("by").asString(ask.model()), refusals(said.path("refusals"))));
                        return;
                    }
                    if (said.has("declined")) {
                        ask.answer().completeExceptionally(new Declined(refusals(said.path("declined"))));
                        return;
                    }
                    if (said.has("limit")) {
                        ask.answer().completeExceptionally(new Limited(said.path("failed").asString(""),
                                Json.MAPPER.treeToValue(said.path("limit"), Limit.class)));
                        return;
                    }
                    if (!said.has("more")) {
                        why = said.path("failed").asString("Claude gave no answer.");
                        return;
                    }
                    String more = said.path("more").asString("");
                    boolean again = said.path("again").asBoolean(false);
                    if (again) {
                        text.setLength(0);
                    }
                    if (again || !more.isEmpty()) {
                        text.append(more);
                        ask.soFar().accept(text.toString());
                    }
                }
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "the runner's answer broke off: began={0} again={1} cause={2}",
                        began, ask.again(), e.toString());
                if (began) {
                    why = "The Claude runner stopped before finishing its answer.";
                } else if (!ask.again()) {
                    // A connection that died while it waited says nothing: the next one is asked, once.
                    handedOn = asked.offer(new Ask(ask.model(), ask.effort(), ask.prompt(), ask.soFar(),
                            ask.answer(), true), patience.toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        } catch (IOException | InterruptedException | RuntimeException e) {
            // A caller that was not the runner, or a runner that left while it waited.
        } finally {
            if (ask != null && !handedOn) {
                ask.answer().completeExceptionally(new Failed(why));
            }
        }
    }

    private static List<Refusal> refusals(JsonNode sent) {
        return List.of(Json.MAPPER.treeToValue(sent, Refusal[].class));
    }
}
