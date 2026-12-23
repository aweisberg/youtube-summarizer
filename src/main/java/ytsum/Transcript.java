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

import java.util.ArrayList;
import java.util.List;

/**
 * A video's captions as lines of about fifteen seconds each, held as one text so that a phrase is found
 * even where it runs across two captions. Line {@code i} is {@code text[starts[i], starts[i+1])} without
 * the space that ends it, and begins {@code seconds[i]} into the video. For searching, the lines are
 * gathered into passages of a few sentences: passage {@code p} begins with line {@code passages[p]}.
 */
public final class Transcript {
    private static final int LINE_MS = 15_000;
    private static final int LINE_CHARS = 350;
    /**
     * A passage is closed once it is this long: enough to be about something, short enough to be about
     * one thing. Of the sizes tried, this is the one at which the embedding model most often put the
     * passage that answers a question first; at twice the size a passage of speech wanders over several
     * subjects, and a single line says too little.
     */
    static final int PASSAGE_CHARS = 250;

    private final String text;
    private final int[] starts;
    private final int[] seconds;
    private final int[] passages;

    private Transcript(String text, int[] starts, int[] seconds) {
        this.text = text;
        this.starts = starts;
        this.seconds = seconds;
        List<Integer> first = new ArrayList<>();
        for (int i = 0; i < starts.length; i++) {
            if (first.isEmpty() || starts[i] - starts[first.getLast()] >= PASSAGE_CHARS) {
                first.add(i);
            }
        }
        this.passages = first.stream().mapToInt(Integer::intValue).toArray();
    }

    public static Transcript of(List<Video.Cue> cues) {
        StringBuilder text = new StringBuilder();
        List<Integer> starts = new ArrayList<>();
        List<Integer> seconds = new ArrayList<>();
        int lineStartMs = 0;
        int lineChars = 0;
        for (Video.Cue cue : cues) {
            String words = clean(cue.text());
            if (words.isEmpty()) {
                continue;
            }
            boolean first = starts.isEmpty();
            if (first || cue.startMs() - lineStartMs >= LINE_MS || lineChars >= LINE_CHARS) {
                starts.add(text.length());
                seconds.add(Math.max(cue.startMs(), 0) / 1000);
                lineStartMs = cue.startMs();
                lineChars = 0;
            }
            text.append(words).append(' ');
            lineChars += words.length() + 1;
        }
        return new Transcript(text.toString(),
                starts.stream().mapToInt(Integer::intValue).toArray(),
                seconds.stream().mapToInt(Integer::intValue).toArray());
    }

    /** Captions carry line breaks and odd spacing that mean nothing once the text is read as prose. */
    private static String clean(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        boolean space = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '\u00a0' || c == '\u200b') {
                if (!space) {
                    out.append(' ');
                    space = true;
                }
            } else {
                out.append(c);
                space = false;
            }
        }
        return out.toString().strip();
    }

    public int lines() {
        return starts.length;
    }

    public String line(int i) {
        int end = i + 1 < starts.length ? starts[i + 1] : text.length();
        return text.substring(starts[i], end - 1);
    }

    public int secondsAt(int i) {
        return seconds[i];
    }

    /** The whole text. */
    public String text() {
        return text;
    }

    /** The text in passages, for searching. */
    public List<String> passages() {
        List<String> out = new ArrayList<>(passages.length);
        for (int p = 0; p < passages.length; p++) {
            int end = p + 1 < passages.length ? starts[passages[p + 1]] : text.length();
            out.add(text.substring(starts[passages[p]], end - 1));
        }
        return out;
    }

    /** When in the video the character at {@code offset} of passage {@code p} is said. */
    public int secondsIn(int p, int offset) {
        return seconds[lineAt(starts[passages[p]] + offset)];
    }

    /** The line that holds the character at {@code offset} of {@link #text()}. */
    public int lineAt(int offset) {
        int lo = 0;
        int hi = starts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= offset) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    /** What the model reads: plain text, each line led by its time, as {@code [12:34] words}. */
    public String forPrompt() {
        StringBuilder out = new StringBuilder(text.length() + starts.length * 10);
        for (int i = 0; i < starts.length; i++) {
            out.append('[').append(clock(seconds[i])).append("] ").append(line(i)).append('\n');
        }
        return out.toString();
    }

    /** {@code 0:07}, {@code 12:34}, {@code 1:02:03}. */
    public static String clock(int seconds) {
        int h = seconds / 3600;
        int m = seconds % 3600 / 60;
        int s = seconds % 60;
        return h > 0 ? "%d:%02d:%02d".formatted(h, m, s) : "%d:%02d".formatted(m, s);
    }
}
