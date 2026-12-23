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

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * The page and its JSON API, on the JDK's own HTTPS server.
 *
 * <p>Only a holder of the client certificate gets as far as this class ({@link Tls}). What is defended
 * here is that holder's browser being used against them by another site, since the browser presents the
 * certificate to anyone who asks it to load this address: every API call must come from this page itself
 * ({@code Sec-Fetch-Site: same-origin}) and carry a header that a page of another site cannot send. The
 * page is given a content policy under which it runs no script but its own, and text from YouTube or
 * Claude is only ever placed in it as text.
 */
public final class WebServer {
    private static final System.Logger LOG = System.getLogger(WebServer.class.getName());
    private static final int MOST_BODY = 64 * 1024;
    private static final int MOST_REQUEST_CHARS = 4000;
    private static final int PAGE = 50;
    private static final String JSON = "application/json; charset=utf-8";

    private static final String POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "img-src 'self' https://i.ytimg.com; frame-src https://www.youtube-nocookie.com; "
            + "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private record Asset(String type, byte[] body) {}

    private record Response(int status, String type, byte[] body) {}

    /** A request that is turned away, with a sentence for whoever sent it. */
    private static final class Refused extends RuntimeException {
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    record Line(int s, String text) {}

    record VideoView(Video video, List<Line> lines, List<Library.Ref> summaries) {}

    /** {@code limit} is the usage limit that {@code error} came from, when it did, for the user to act on. */
    record SummaryView(String id, String status, String error, Assistant.Limit limit, String text, String note,
            Instant createdAt, String model, String effort, String verbosity, String request, Long millis,
            Video video) {}

    record Options(List<String> models, List<String> efforts, List<String> verbosities, String model,
            String effort, String verbosity, Instant certificateEnds) {}

    private final Config config;
    private final Library library;
    private final Jobs jobs;
    private final Instant certificateEnds;
    private final Map<String, Asset> assets;
    private final HttpsServer server;

    private WebServer(Config config, Library library, Jobs jobs, SSLContext tls, Instant certificateEnds)
            throws IOException {
        this.config = config;
        this.library = library;
        this.jobs = jobs;
        this.certificateEnds = certificateEnds;
        this.assets = Map.of(
                "/", asset("index.html", "text/html; charset=utf-8"),
                "/app.js", asset("app.js", "text/javascript; charset=utf-8"),
                "/app.css", asset("app.css", "text/css; charset=utf-8"),
                "/icon.svg", asset("icon.svg", "image/svg+xml"));
        limitRequestTime();
        this.server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName(config.bind()), config.port()), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters parameters) {
                parameters.setSSLParameters(Tls.parameters(getSSLContext()));
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
    }

    /**
     * A client gets this long to send a request, headers and body; one that takes longer is cut off. The
     * JDK's server takes the limit from a system property, read once when the server is first used, and has
     * none unless told. A connection that sends nothing at all it closes by itself, within a minute.
     */
    static final String REQUEST_TIME = "sun.net.httpserver.maxReqTime";
    private static final String REQUEST_SECONDS = "30";

    private static void limitRequestTime() {
        if (System.getProperty(REQUEST_TIME) == null) {
            System.setProperty(REQUEST_TIME, REQUEST_SECONDS);
        }
    }

    /** {@code certificateEnds} is when the server's own certificate does, for the page to warn of in time. */
    public static WebServer start(Config config, Library library, Jobs jobs, SSLContext tls, Instant certificateEnds)
            throws IOException {
        WebServer web = new WebServer(config, library, jobs, tls, certificateEnds);
        web.server.start();
        return web;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        server.stop(0);
    }

    /** The files of the page are read once from inside the program; no request names a file. */
    private static Asset asset(String name, String type) throws IOException {
        try (InputStream in = WebServer.class.getResourceAsStream("/web/" + name)) {
            if (in == null) {
                throw new IOException("missing page file " + name);
            }
            return new Asset(type, in.readAllBytes());
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        Response response;
        try {
            response = route(exchange);
        } catch (Refused e) {
            response = json(e.status, Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "request failed: " + exchange.getRequestMethod() + " "
                    + exchange.getRequestURI(), e);
            response = json(500, Map.of("error", "Something went wrong inside the summarizer."));
        }
        try (exchange) {
            Headers headers = exchange.getResponseHeaders();
            headers.set("Content-Type", response.type());
            headers.set("Content-Security-Policy", POLICY);
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "strict-origin-when-cross-origin");
            headers.set("Cross-Origin-Opener-Policy", "same-origin");
            headers.set("Cross-Origin-Resource-Policy", "same-origin");
            headers.set("Strict-Transport-Security", "max-age=31536000");
            headers.set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(response.status(), response.body().length == 0 ? -1 : response.body().length);
            if (response.body().length > 0) {
                exchange.getResponseBody().write(response.body());
            }
        }
    }

    private Response route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith("/api/")) {
            Asset asset = assets.get(path);
            if (asset == null) {
                throw new Refused(404, "No such page.");
            }
            if (!method.equals("GET")) {
                throw new Refused(405, "Only GET.");
            }
            requireOwnPageOrVisit(exchange, path);
            return new Response(200, asset.type(), asset.body());
        }
        requireOwnPage(exchange, method);
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        return switch (method + " " + path) {
            case "GET /api/options" -> json(200, new Options(config.models(), Config.EFFORTS,
                    List.copyOf(Prompts.VERBOSITY.keySet()), config.defaultModel(), config.defaultEffort(),
                    Prompts.DEFAULT_VERBOSITY, certificateEnds));
            case "GET /api/channels" -> json(200, library.channels());
            case "GET /api/history" -> json(200, history(query));
            case "POST /api/summaries" -> json(202, Map.of("id", jobs.start(request(body(exchange)))));
            default -> {
                String summary = path.startsWith("/api/summaries/") ? path.substring("/api/summaries/".length()) : null;
                String video = path.startsWith("/api/videos/") ? path.substring("/api/videos/".length()) : null;
                if (method.equals("GET") && summary != null) {
                    yield json(200, summary(summary));
                }
                if (method.equals("GET") && video != null) {
                    yield json(200, video(video));
                }
                if (method.equals("DELETE") && summary != null) {
                    yield removed(Library.summaryId(summary) && library.removeSummary(summary), "No such summary.");
                }
                if (method.equals("DELETE") && video != null) {
                    yield removed(VideoId.valid(video) && library.removeVideo(video), "No such video.");
                }
                throw new Refused(404, "No such address.");
            }
        };
    }

    private static Response removed(boolean done, String otherwise) {
        if (!done) {
            throw new Refused(404, otherwise);
        }
        return json(200, Map.of());
    }

    /**
     * An API call must be made by this page: same origin, with the header only it can add. One that
     * changes anything must also name this site as where it comes from.
     */
    private static void requireOwnPage(HttpExchange exchange, String method) {
        Headers headers = exchange.getRequestHeaders();
        if (!method.equals("GET") && !method.equals("POST") && !method.equals("DELETE")) {
            throw new Refused(405, "Only GET, POST and DELETE.");
        }
        boolean own = "same-origin".equals(headers.getFirst("Sec-Fetch-Site")) && "1".equals(headers.getFirst("X-Ytsum"));
        if (!method.equals("GET")) {
            own &= ("https://" + headers.getFirst("Host")).equals(headers.getFirst("Origin"));
        }
        if (method.equals("POST")) {
            String type = headers.getFirst("Content-Type");
            own &= type != null && type.startsWith("application/json");
        }
        if (!own) {
            throw new Refused(403, "This address answers only its own page.");
        }
    }

    /** The page's files go to the page, or to someone opening the address; another site may only link to {@code /}. */
    private static void requireOwnPageOrVisit(HttpExchange exchange, String path) {
        Headers headers = exchange.getRequestHeaders();
        String site = headers.getFirst("Sec-Fetch-Site");
        boolean visit = path.equals("/") && "navigate".equals(headers.getFirst("Sec-Fetch-Mode"))
                && "document".equals(headers.getFirst("Sec-Fetch-Dest"));
        if (site != null && !site.equals("same-origin") && !site.equals("none") && !visit) {
            throw new Refused(403, "This address answers only its own page.");
        }
    }

    private static byte[] body(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MOST_BODY + 1);
        if (body.length > MOST_BODY) {
            throw new Refused(413, "That request is too large.");
        }
        return body;
    }

    private Jobs.Request request(byte[] body) {
        JsonNode sent;
        try {
            sent = Json.MAPPER.readTree(body);
        } catch (JacksonException e) {
            throw new Refused(400, "That request could not be read.");
        }
        String videoId = VideoId.parse(sent.path("video").asString(""))
                .orElseThrow(() -> new Refused(400, "That is not the address of a YouTube video."));
        String model = sent.path("model").asString(config.defaultModel());
        String effort = sent.path("effort").asString(config.defaultEffort());
        String verbosity = sent.path("verbosity").asString(Prompts.DEFAULT_VERBOSITY);
        String request = sent.path("request").asString("").strip();
        if (!config.models().contains(model) || !Config.EFFORTS.contains(effort)
                || !Prompts.VERBOSITY.containsKey(verbosity)) {
            throw new Refused(400, "Unknown model, effort or length.");
        }
        if (request.length() > MOST_REQUEST_CHARS) {
            throw new Refused(400, "Your own request is limited to " + MOST_REQUEST_CHARS + " characters.");
        }
        return new Jobs.Request(videoId, model, effort, verbosity, request);
    }

    private SummaryView summary(String id) {
        if (!Library.summaryId(id)) {
            throw new Refused(404, "No such summary.");
        }
        Optional<Jobs.State> running = jobs.state(id);
        if (running.isPresent()) {
            Jobs.State s = running.get();
            Jobs.Request r = s.request();
            return new SummaryView(id, s.phase().name().toLowerCase(), s.error(), s.limit(), s.text(), s.note(), s.createdAt(),
                    r.model(), r.effort(), r.verbosity(), r.request(), null, s.video());
        }
        Summary s = library.summary(id).orElseThrow(() -> new Refused(404, "No such summary."));
        return new SummaryView(id, "done", null, null, s.text(), s.note(), s.createdAt(), s.model(), s.effort(), s.verbosity(),
                s.request(), s.millis(), library.video(s.videoId()).map(Library.Entry::video).orElse(null));
    }

    private VideoView video(String id) {
        Library.Entry entry = (VideoId.valid(id) ? library.video(id) : Optional.<Library.Entry>empty())
                .orElseThrow(() -> new Refused(404, "No such video."));
        Transcript transcript = entry.transcript();
        List<Line> lines = new ArrayList<>(transcript.lines());
        for (int i = 0; i < transcript.lines(); i++) {
            lines.add(new Line(transcript.secondsAt(i), transcript.line(i)));
        }
        return new VideoView(entry.video(), lines, library.summariesOf(id));
    }

    private Library.Page history(Map<String, String> query) {
        try {
            Library.Scope scope = switch (query.getOrDefault("in", "all")) {
                case "title" -> Library.Scope.TITLE;
                case "title_creator" -> Library.Scope.TITLE_CREATOR;
                case "transcript" -> Library.Scope.TRANSCRIPT;
                case "summary" -> Library.Scope.SUMMARY;
                default -> Library.Scope.ALL;
            };
            Library.Sort sort = switch (query.getOrDefault("sort", "best")) {
                case "time" -> Library.Sort.TIME;
                case "creator" -> Library.Sort.CREATOR;
                default -> Library.Sort.BEST;
            };
            String text = query.getOrDefault("q", "");
            if (text.length() > 200) {
                throw new Refused(400, "That search is too long.");
            }
            return library.history(new Library.Query(text, scope, query.get("channel"),
                    instant(query.get("from")), instant(query.get("to")), sort),
                    Integer.parseInt(query.getOrDefault("offset", "0")), PAGE);
        } catch (NumberFormatException e) {
            throw new Refused(400, "That search could not be read.");
        }
    }

    /** A moment sent as milliseconds since 1970, which is how the page turns a local date into one. */
    private static Instant instant(String millis) {
        return millis == null || millis.isEmpty() ? null : Instant.ofEpochMilli(Long.parseLong(millis));
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    try {
                        out.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
                    } catch (IllegalArgumentException e) {
                        throw new Refused(400, "That address could not be read.");
                    }
                }
            }
        }
        return out;
    }

    private static Response json(int status, Object value) {
        return new Response(status, JSON, Json.MAPPER.writeValueAsBytes(value));
    }
}
