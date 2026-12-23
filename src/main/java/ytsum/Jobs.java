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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;

/**
 * Summaries being made. A request is answered at once with the id its summary will have; the work runs
 * behind it: fetch the video unless it is kept already, ask Claude, keep the result. A summary that is
 * finished lives in the {@link Library}; one that failed is remembered here, with why, until a restart.
 *
 * <p>A model whose safety checks refuse the video is not the end. The claude program turns by itself to the
 * model Anthropic names for that kind of refusal; when that ends in a refusal too, the other models this
 * app offers are asked in turn. The summary says who declined, why, and who wrote it.
 */
public final class Jobs {
    private static final System.Logger LOG = System.getLogger(Jobs.class.getName());
    /** Summaries written at once. */
    static final int AT_ONCE = 2;
    private static final int REMEMBERED = 100;
    /** Roughly 400,000 tokens. A longer transcript is refused rather than sent to fail. */
    private static final int MOST_CHARS = 1_500_000;

    public record Request(String videoId, String model, String effort, String verbosity, String request) {}

    public enum Phase { WAITING, FETCHING, SUMMARIZING, FAILED }

    /**
     * {@code text} is what Claude has written so far; {@code note} says which models have declined;
     * {@code limit} is the usage limit a failure came from, or null; {@code video} is null until it is fetched.
     */
    public record State(String id, Request request, Instant createdAt, Phase phase, String text, String note,
            String error, Assistant.Limit limit, Video video) {}

    private final Library library;
    private final VideoSource source;
    private final Assistant assistant;
    private final List<String> models;
    private final Semaphore slots = new Semaphore(AT_ONCE, true);
    private final Map<String, State> states = new LinkedHashMap<>();

    /** {@code models} are asked, in this order, when the model a summary was asked of declines. */
    public Jobs(Library library, VideoSource source, Assistant assistant, List<String> models) {
        this.library = library;
        this.source = source;
        this.assistant = assistant;
        this.models = List.copyOf(models);
    }

    /** The id of the summary that is now being made. */
    public String start(Request request) {
        String id = UUID.randomUUID().toString();
        Video known = library.video(request.videoId()).map(Library.Entry::video).orElse(null);
        put(new State(id, request, Instant.now(), Phase.WAITING, "", "", null, null, known));
        Thread.ofVirtual().name("summary-" + id).start(() -> run(id, request));
        return id;
    }

    public synchronized Optional<State> state(String id) {
        return Optional.ofNullable(states.get(id));
    }

    private synchronized void put(State state) {
        states.put(state.id(), state);
        Iterator<String> oldest = states.keySet().iterator();
        while (states.size() > REMEMBERED && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    private synchronized void update(String id, Phase phase, String text, String note, String error, Video video) {
        State now = states.get(id);
        if (now != null) {
            states.put(id, new State(id, now.request(), now.createdAt(), phase, text, note, error, null,
                    video == null ? now.video() : video));
        }
    }

    private synchronized void done(String id) {
        states.remove(id);
    }

    private void run(String id, Request request) {
        long began = System.nanoTime();
        try {
            slots.acquire();
            try {
                Optional<Library.Entry> kept = library.video(request.videoId());
                Library.Entry entry;
                if (kept.isPresent()) {
                    entry = kept.get();
                } else {
                    update(id, Phase.FETCHING, "", "", null, null);
                    entry = library.add(source.fetch(request.videoId()));
                }
                if (entry.transcript().text().length() > MOST_CHARS) {
                    throw new Assistant.Failed("This video's transcript is too long to summarize in one piece.");
                }
                update(id, Phase.SUMMARIZING, "", "", null, entry.video());
                Summary summary = write(id, request, entry, began);
                if (!library.add(summary)) {
                    fail(id, request, "The video was removed while its summary was being written.", null);
                    return;
                }
                done(id);
                LOG.log(System.Logger.Level.INFO, "summary id={0} video={1} model={2} effort={3} millis={4}",
                        id, request.videoId(), summary.model(), request.effort(), String.valueOf(summary.millis()));
            } finally {
                slots.release();
            }
        } catch (Assistant.Limited e) {
            // Not a cue to ask another model: the user may rather wait, and is told enough to choose.
            fail(id, request, e.getMessage(), null);
            limited(id, e.limit);
        } catch (VideoSource.Unavailable | Assistant.Failed e) {
            fail(id, request, e.getMessage(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(id, request, "Interrupted.", null);
        } catch (RuntimeException | Error e) {
            // An Error too: a summary that ran out of memory must not stay "being written" for ever.
            fail(id, request, "Something went wrong inside the summarizer; its log has the details.", e);
        }
    }

    /** Asks the model the request names and then, for as long as each one declines, the others. */
    private Summary write(String id, Request request, Library.Entry entry, long began) throws Assistant.Failed {
        String prompt = Prompts.message(entry.video(), entry.transcript(), request.verbosity(), request.request());
        LinkedHashSet<String> inTurn = new LinkedHashSet<>(List.of(request.model()));
        inTurn.addAll(models);
        List<Assistant.Refusal> refusals = new ArrayList<>();
        for (String model : inTurn) {
            String note = refusals.isEmpty() ? "" : declined(refusals) + "Asking " + model + " instead.";
            update(id, Phase.SUMMARIZING, "", note, null, null);
            try {
                Assistant.Answer answer = assistant.ask(model, request.effort(), prompt,
                        soFar -> update(id, Phase.SUMMARIZING, soFar, note, null, null));
                refusals.addAll(answer.refusals());
                // Named as it was asked for, unless another model wrote it: then by that model's own name.
                String by = refusals.isEmpty() || answer.by().isBlank() ? model : answer.by();
                return new Summary(id, request.videoId(), state(id).orElseThrow().createdAt(), by,
                        request.effort(), request.verbosity(), request.request(), answer.text(),
                        (System.nanoTime() - began) / 1_000_000,
                        refusals.isEmpty() ? "" : declined(refusals) + by + " wrote this summary instead.");
            } catch (Assistant.Declined e) {
                LOG.log(System.Logger.Level.INFO, "declined id={0} video={1} asked={2} refusals={3}",
                        id, request.videoId(), model, e.refusals);
                refusals.addAll(e.refusals);
                if (e.refusals.stream().anyMatch(r -> r.category().equals("reasoning_extraction"))) {
                    // The request is what was refused, and every model would refuse it alike.
                    throw new Assistant.Failed(declined(refusals) + "Ask for a short explanation of the video's "
                            + "points rather than for Claude's reasoning word for word.");
                }
            }
        }
        throw new Assistant.Failed(declined(refusals) + "No other model is left to ask.");
    }

    /** Who declined, in turn, and the reason each gave, as sentences. */
    private static String declined(List<Assistant.Refusal> refusals) {
        StringBuilder out = new StringBuilder();
        for (Assistant.Refusal refusal : refusals) {
            out.append(refusal.model().isBlank() ? "A model" : refusal.model())
                    .append(" declined to summarize this video")
                    .append(refusal.category().isEmpty() ? "" : " (" + refusal.category() + ")")
                    .append(refusal.reason().isEmpty() ? ". " : ": “" + refusal.reason() + "” ");
        }
        return out.toString();
    }

    private synchronized void limited(String id, Assistant.Limit limit) {
        State now = states.get(id);
        if (now != null) {
            states.put(id, new State(id, now.request(), now.createdAt(), now.phase(), now.text(), now.note(),
                    now.error(), limit, now.video()));
        }
    }

    private void fail(String id, Request request, String message, Throwable cause) {
        LOG.log(System.Logger.Level.WARNING, "summary failed id=" + id + " video=" + request.videoId()
                + " reason=" + message, cause);
        update(id, Phase.FAILED, "", "", message, null);
    }
}
