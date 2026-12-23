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

import java.nio.file.Path;
import java.util.Optional;

/** Starts the summarizer: {@code java -jar ytsum.jar /path/to/ytsum.properties}. */
public final class Main {
    private Main() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("usage: java -jar ytsum.jar <settings file>");
            System.exit(2);
        }
        // The JDK server's own limits on a slow or greedy connection. They must be set before it loads.
        System.setProperty("sun.net.httpserver.maxReqTime", "30");
        System.setProperty("sun.net.httpserver.maxRspTime", "120");
        System.setProperty("jdk.httpserver.maxConnections", "200");

        Config config = Config.load(Path.of(args[0]));
        // Without a model the library is searched by words alone.
        Optional<Embedder> embedder = config.embedModel()
                .map(dir -> (Embedder) Bert.load(dir, config.embedQueryPrefix(), config.embedLeast()));
        embedder.ifPresent(e -> System.getLogger(Main.class.getName()).log(System.Logger.Level.INFO,
                "searching by meaning with model={0}", e.name()));
        Library library = Library.open(config.data(), embedder);
        Path work = config.data().resolve("work");
        // With claude.runner_port set, Claude and its login are elsewhere (ClaudeRunner), and connect to here.
        Assistant assistant = config.claudeRunnerPort().isPresent()
                ? ClaudeLink.listen(config.claudeRunnerPort().get())
                : new Claude(config.claude().orElseThrow(), work.resolve("claude"), config.path(),
                        config.claudeTokenFile(), config.claudeTimeout());
        Jobs jobs = new Jobs(library, new YtDlp(config.ytDlp(), work.resolve("fetch"), config.path()), assistant,
                config.models());
        WebServer web = WebServer.start(config, library, jobs,
                Tls.context(config.keystore(), config.keystorePasswordFile(), config.ca()),
                Tls.certificateEnds(config.keystore(), config.keystorePasswordFile()));
        System.getLogger(Main.class.getName()).log(System.Logger.Level.INFO,
                "listening bind={0} port={1} data={2}", config.bind(), String.valueOf(web.port()), config.data());
    }
}
