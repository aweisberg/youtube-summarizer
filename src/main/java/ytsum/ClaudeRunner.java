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
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.JsonNode;

/**
 * Runs Claude for the summarizer from outside it, so that the Claude login is never where the internet
 * reaches.
 *
 * <p>The summarizer runs in a container; this runs on the machine that hosts it, and is the only thing that
 * holds the login. It listens to nothing. It connects to a port of the summarizer's, waits to be asked, and
 * answers. What it takes from the summarizer is a model's name and an effort, each checked here, and the
 * text to answer, which goes to the claude program's input unread. The instructions Claude works under and
 * the flags it is run with are this side's alone ({@link Claude}). Whoever took over the summarizer could
 * have summaries written, and no more.
 *
 * <p>Each side sends JSON objects, one after another. The runner connects and says {@link #HELLO}. The
 * summarizer answers {@link #IDLE} when it has had nothing to ask for a while, and the runner connects
 * again; or it asks, {@code {"model", "effort", "prompt"}}. The runner then sends {@code {"more": text}}
 * each time the answer changes ({@code "again"} when it starts from nothing) and, with no text, every few
 * seconds while it does not. It ends with {@code {"answer": all of it, "by": the model, "refusals": of the
 * models that declined before it}}, with {@code {"declined": the refusals}} when every model the program
 * tried declined, or with {@code {"failed": why}}, which has a {@code "limit"} when a usage limit is why.
 */
public final class ClaudeRunner implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(ClaudeRunner.class.getName());

    static final Map<String, Integer> HELLO = Map.of("runner", 1);
    static final Map<String, Boolean> IDLE = Map.of("idle", true);

    /** The summarizer says {@link #IDLE} well within this; longer silence means the connection is dead. */
    private static final int SILENCE_MILLIS = 60_000;
    private static final int RETRY_MILLIS = 2_000;
    /**
     * How often the runner says that an answer is still being written. A summarizer that hears nothing for
     * several of these gives the answer up; a runner that cannot say it stops Claude.
     */
    static final Duration BEAT = Duration.ofSeconds(10);

    private final InetSocketAddress summarizer;
    private final Assistant claude;
    private final Duration beat;
    private volatile boolean closed;

    private ClaudeRunner(InetSocketAddress summarizer, Assistant claude, Duration beat) {
        this.summarizer = summarizer;
        this.claude = claude;
        this.beat = beat;
    }

    /**
     * {@code java -cp ytsum.jar ytsum.ClaudeRunner /path/to/runner.properties}. The settings: {@code claude},
     * the program; {@code claude.token_file}, a login token, if the program's own login is not used;
     * {@code summarizer}, where to connect (127.0.0.1:8445); {@code path}; {@code claude.timeout_minutes}.
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: java -cp ytsum.jar ytsum.ClaudeRunner <settings file>");
            System.exit(2);
        }
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(Path.of(args[0]))) {
            p.load(in);
        }
        String[] where = p.getProperty("summarizer", "127.0.0.1:8445").split(":");
        Path program = Path.of(p.getProperty("claude", ""));
        if (where.length != 2 || !program.isAbsolute()) {
            throw new IllegalArgumentException("claude must be an absolute path, and summarizer a host:port");
        }
        Claude claude = new Claude(program, Path.of(System.getProperty("java.io.tmpdir"), "claude"),
                p.getProperty("path", "/usr/bin:/bin"),
                Optional.ofNullable(p.getProperty("claude.token_file")).map(Path::of),
                Duration.ofMinutes(Long.parseLong(p.getProperty("claude.timeout_minutes", "15"))));
        start(new InetSocketAddress(where[0], Integer.parseInt(where[1])), claude, BEAT);
        LOG.log(System.Logger.Level.INFO, "answering the summarizer at {0}:{1}", where[0], where[1]);
        new CountDownLatch(1).await();
    }

    /** Keeps as many connections waiting at {@code summarizer} as it writes summaries at once. */
    static ClaudeRunner start(InetSocketAddress summarizer, Assistant claude, Duration beat) {
        ClaudeRunner runner = new ClaudeRunner(summarizer, claude, beat);
        for (int i = 0; i < Jobs.AT_ONCE; i++) {
            Thread.ofPlatform().daemon().name("claude-runner-" + i).start(runner::work);
        }
        return runner;
    }

    @Override
    public void close() {
        closed = true;
    }

    /** The JSON objects that arrive on {@code in}, one at a time, as far as the mapper's own limits allow. */
    static Iterator<JsonNode> messages(InputStream in) {
        return Json.MAPPER.readerFor(JsonNode.class).readValues(in);
    }

    static void send(OutputStream out, Map<String, ?> message) throws IOException {
        byte[] bytes = Json.MAPPER.writeValueAsBytes(message);
        synchronized (out) {
            out.write(bytes);
            out.write('\n');
            out.flush();
        }
    }

    private void work() {
        boolean lost = false;
        while (!closed) {
            try (Socket socket = new Socket()) {
                socket.connect(summarizer, 5_000);
                socket.setSoTimeout(SILENCE_MILLIS);
                OutputStream out = socket.getOutputStream();
                send(out, HELLO);
                if (lost) {
                    LOG.log(System.Logger.Level.INFO, "reached the summarizer again");
                    lost = false;
                }
                JsonNode asked = messages(socket.getInputStream()).next();
                if (!asked.has("idle")) {
                    answer(asked, out);
                }
            } catch (IOException | RuntimeException e) {
                // Jackson reports what it cannot read, and a connection that ends, as its own exceptions.
                if (!lost && !closed) {
                    LOG.log(System.Logger.Level.WARNING, "the line to the summarizer at {0} broke: {1}", summarizer, e.toString());
                    lost = true;
                }
                try {
                    Thread.sleep(RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    /** Answers a request, or refuses one the summarizer would not make by closing the connection. */
    private void answer(JsonNode asked, OutputStream out) throws IOException {
        String model = asked.path("model").asString("");
        String effort = asked.path("effort").asString("");
        String prompt = asked.path("prompt").asString("");
        if (!model.matches(Config.MODEL_NAME) || !Config.EFFORTS.contains(effort) || prompt.isBlank()) {
            throw new IOException("not a request the summarizer makes");
        }
        int[] sent = {0};
        FutureTask<Assistant.Answer> answer = new FutureTask<>(() -> claude.ask(model, effort, prompt, soFar -> {
            try {
                boolean again = soFar.length() < sent[0];
                send(out, Map.of("more", soFar.substring(again ? 0 : sent[0]), "again", again));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            sent[0] = soFar.length();
        }));
        Thread.ofVirtual().name("claude-ask").start(answer);
        try {
            while (true) {
                try {
                    Assistant.Answer written = answer.get(beat.toMillis(), TimeUnit.MILLISECONDS);
                    send(out, Map.of("answer", written.text(), "by", written.by(), "refusals", written.refusals()));
                    return;
                } catch (TimeoutException e) {
                    send(out, Map.of("more", ""));
                }
            }
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case Assistant.Declined declined -> send(out, Map.of("declined", declined.refusals));
                case Assistant.Limited limited ->
                        send(out, Map.of("failed", limited.getMessage(), "limit", limited.limit));
                case Assistant.Failed failed -> send(out, Map.of("failed", failed.getMessage()));
                default -> throw new IOException(e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            // Nothing when the answer is in. When the summarizer has gone, this stops the claude program.
            answer.cancel(true);
        }
    }
}
