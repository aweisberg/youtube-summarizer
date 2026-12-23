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
import java.util.List;
import java.util.function.Consumer;

/** Something that writes a summary: the claude program, the way to where it runs, or what a test puts in its place. */
public interface Assistant {
    /**
     * The answer to {@code prompt}, written under {@link Prompts#SYSTEM}. {@code soFar} is given the text
     * written so far each time it changes: it grows, and starts again from nothing when a model declines.
     */
    Answer ask(String model, String effort, String prompt, Consumer<String> soFar) throws Failed;

    /**
     * One model's safety checks ending its answer, before it began or partway through. {@code category} is
     * the kind of refusal, such as {@code cyber}, and {@code reason} what was said of it; either may be empty.
     */
    record Refusal(String model, String category, String reason) {}

    /**
     * {@code by} is the model that wrote {@code text}. It is not the one that was asked when that one
     * declined and the claude program turned to another by itself; {@code refusals} then say who declined.
     */
    record Answer(String text, String by, List<Refusal> refusals) {}

    /**
     * A usage limit that was reached: its {@code kind} as the claude program names it, such as
     * {@code five_hour} or {@code seven_day}, or empty; and when it lifts, or null when that was not said.
     */
    record Limit(String kind, Instant resets) {}

    /** No answer came; the message is a sentence fit to show the user. */
    class Failed extends Exception {
        public Failed(String message) {
            super(message);
        }
    }

    /**
     * A usage limit stood in the way. The message is the program's own account of it. Whether to ask
     * another model or to wait is for whoever asked to decide, so nothing else is tried here.
     */
    final class Limited extends Failed {
        public final Limit limit;

        public Limited(String message, Limit limit) {
            super(message);
            this.limit = limit;
        }
    }

    /**
     * Every model that was tried declined. A model asked by another name has checks of its own and may
     * well answer.
     */
    final class Declined extends Failed {
        public final List<Refusal> refusals;

        public Declined(List<Refusal> refusals) {
            super("Claude's safety checks declined the request.");
            this.refusals = List.copyOf(refusals);
        }
    }
}
