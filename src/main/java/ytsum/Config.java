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
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/** The settings file: Java properties, every path absolute. {@code docker/ytsum.properties} is the one the container uses. */
public record Config(
        String bind, int port, Path data,
        Path keystore, Path keystorePasswordFile, Path ca,
        Path ytDlp, Optional<Path> claude, Optional<Path> claudeTokenFile, Optional<Integer> claudeRunnerPort, String path,
        List<String> models, String defaultModel, String defaultEffort, Duration claudeTimeout,
        Optional<Path> embedModel, String embedQueryPrefix, float embedLeast) {

    public static final List<String> EFFORTS = List.of("low", "medium", "high", "xhigh", "max");

    /** A model name becomes an argument of the claude program, so it is held to a plain shape. */
    public static final String MODEL_NAME = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}";

    public static Config load(Path file) {
        Properties p = new Properties();
        try (Reader in = Files.newBufferedReader(file)) {
            p.load(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> models = List.of(p.getProperty("models", "opus,sonnet,haiku,fable").split("\\s*,\\s*"));
        Config config = new Config(
                p.getProperty("bind", "::"),
                Integer.parseInt(p.getProperty("port", "8444")),
                path(p, "data"),
                path(p, "tls.keystore"), path(p, "tls.keystore_password_file"), path(p, "tls.ca"),
                path(p, "ytdlp"), Optional.ofNullable(p.getProperty("claude")).map(Path::of),
                Optional.ofNullable(p.getProperty("claude.token_file")).map(Path::of),
                Optional.ofNullable(p.getProperty("claude.runner_port")).map(Integer::valueOf),
                p.getProperty("path", "/opt/homebrew/bin:/usr/bin:/bin"),
                models,
                p.getProperty("default_model", models.getFirst()),
                p.getProperty("default_effort", "high"),
                Duration.ofMinutes(Long.parseLong(p.getProperty("claude.timeout_minutes", "15"))),
                Optional.ofNullable(p.getProperty("embed.model")).map(Path::of),
                // A model's prefix ends in a space, which a settings file would lose to an editor.
                Optional.ofNullable(p.getProperty("embed.query_prefix")).map(String::strip).filter(s -> !s.isEmpty())
                        .map(s -> s + " ").orElse(""),
                Float.parseFloat(p.getProperty("embed.least_likeness", "0.25")));
        for (String model : models) {
            need(model.matches(MODEL_NAME), "models: '" + model + "' is not a model name");
        }
        need(config.claude.isPresent() != config.claudeRunnerPort.isPresent(),
                "set claude, to run the program here, or claude.runner_port, to have a runner elsewhere run it");
        need(config.claude.map(Path::isAbsolute).orElse(true), "claude must be an absolute path");
        need(models.contains(config.defaultModel), "default_model is not one of models");
        need(EFFORTS.contains(config.defaultEffort), "default_effort must be one of " + EFFORTS);
        return config;
    }

    private static Path path(Properties p, String key) {
        String value = p.getProperty(key);
        need(value != null && Path.of(value).isAbsolute(), key + " must be set to an absolute path");
        return Path.of(value);
    }

    private static void need(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
