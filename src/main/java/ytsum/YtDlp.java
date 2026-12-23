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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Fetches a video's details and captions by running yt-dlp, which keeps up with YouTube's changes so that
 * this program does not have to. It is run twice: once to learn what the video is and which caption tracks
 * it has, once to download the one track chosen. It never downloads the video itself.
 */
public final class YtDlp implements VideoSource {
    private static final Duration AT_MOST = Duration.ofMinutes(3);

    private final Path program;
    private final Path work;
    private final Map<String, String> env;

    /** {@code work} is a folder for temporary files; {@code path} is the PATH yt-dlp finds its JavaScript runtime on. */
    public YtDlp(Path program, Path work, String path) {
        this.program = program;
        this.work = work;
        this.env = Map.of("PATH", path, "HOME", System.getProperty("user.home"), "LANG", "en_US.UTF-8");
    }

    @Override
    public Video.Stored fetch(String videoId) throws Unavailable {
        if (!VideoId.valid(videoId)) {
            throw new IllegalArgumentException("not a video id");
        }
        Path dir = null;
        try {
            Files.createDirectories(work);
            dir = Files.createTempDirectory(work, "fetch");
            return fetch(videoId, dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable("Interrupted while fetching the video.");
        } finally {
            delete(dir);
        }
    }

    private Video.Stored fetch(String id, Path dir) throws IOException, InterruptedException, Unavailable {
        String address = "https://www.youtube.com/watch?v=" + id;
        Proc.Result described = run(dir, "--dump-single-json", "--", address);
        JsonNode info;
        try {
            info = Json.MAPPER.readTree(described.out());
        } catch (JacksonException e) {
            throw new Unavailable("yt-dlp's answer about the video could not be read.");
        }
        Captions.Track track = Captions.choose(info)
                .orElseThrow(() -> new Unavailable("This video has no captions, so there is nothing to summarize."));

        Path infoFile = dir.resolve("info.json");
        Files.writeString(infoFile, described.out());
        run(dir, "--load-info-json", infoFile.toString(), track.auto() ? "--write-auto-subs" : "--write-subs",
                "--sub-langs", track.lang(), "--sub-format", "json3", "--paths", dir.toString(),
                "--output", "captions.%(ext)s");
        Path captions = dir.resolve("captions." + track.lang() + ".json3");
        if (!Files.isRegularFile(captions)) {
            throw new Unavailable("YouTube listed captions for this video but did not deliver them.");
        }
        List<Video.Cue> cues;
        try {
            cues = Captions.parseJson3(Json.MAPPER.readTree(Files.readString(captions)));
        } catch (JacksonException e) {
            throw new Unavailable("The captions YouTube delivered could not be read.");
        }
        if (cues.isEmpty()) {
            throw new Unavailable("This video's captions are empty.");
        }
        String date = info.path("upload_date").asString("");
        Video video = new Video(id,
                info.path("title").asString(id),
                info.path("channel").asString(info.path("uploader").asString("")),
                info.path("channel_id").asString(""),
                (int) info.path("duration").asDouble(0),
                date.matches("\\d{8}") ? date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6) : null,
                track.lang().replaceFirst("-orig$", ""),
                track.auto() ? "auto" : "manual",
                Instant.now());
        return new Video.Stored(video, cues);
    }

    /** {@code --ignore-config}: no settings file on this machine may add an option, such as one that runs a command. */
    private Proc.Result run(Path dir, String... arguments) throws IOException, InterruptedException, Unavailable {
        List<String> command = new ArrayList<>(List.of(program.toString(), "--ignore-config", "--no-playlist",
                "--skip-download", "--no-warnings", "--no-progress"));
        command.addAll(List.of(arguments));
        Proc.Result result = Proc.run(command, dir, env, AT_MOST);
        if (result.exit() != 0) {
            throw new Unavailable(result.exit() == -1 ? "yt-dlp took too long." : reason(result.err()));
        }
        return result;
    }

    /** yt-dlp's last error line, without its prefix: "Private video", "Video unavailable" and the like. */
    private static String reason(String err) {
        return err.lines().filter(l -> l.startsWith("ERROR:")).reduce((a, b) -> b)
                .map(l -> l.replaceFirst("^ERROR:\\s*(\\[[^\\]]*\\]\\s*)?([A-Za-z0-9_-]{11}:\\s*)?", ""))
                .map(l -> l.length() > 300 ? l.substring(0, 300) : l)
                .orElse("yt-dlp could not fetch the video.");
    }

    private static void delete(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            // Left for the next start to clear; nothing depends on it.
        }
    }
}
