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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * The real server on a free port, with certificates that {@code scripts/pki} makes for the test, a stand-in
 * for YouTube and one for Claude. Requests are made as Safari makes them, or as someone else would.
 */
class WebServerTest {
    @TempDir
    static Path dir;
    static WebServer web;
    static String base;
    static HttpClient owner;
    static SSLContext ownerTls;

    @BeforeAll
    static void start() throws Exception {
        Path pki = dir.resolve("pki");
        Path tls = dir.resolve("tls");
        pki("ca", pki.toString());
        pki("server", pki.toString(), tls.toString(), "localhost");
        pki("client", pki.toString(), "tester");
        pki("ca", dir.resolve("other").toString());
        pki("client", dir.resolve("other").toString(), "intruder");

        // The JDK's server reads the limit once, when first used: a second here, for a test that waits it out.
        System.setProperty(WebServer.REQUEST_TIME, "1");
        Config config = new Config("::", 0, dir.resolve("data"), tls.resolve("server.p12"), tls.resolve("server.pass"),
                tls.resolve("ca.pem"), Path.of("/unused"), Optional.of(Path.of("/unused")), Optional.empty(), Optional.empty(), "/usr/bin:/bin",
                List.of("opus", "haiku"), "opus", "high", Duration.ofMinutes(1), Optional.empty(), "", 0.5f);
        Library library = Samples.library(config.data());
        Jobs jobs = new Jobs(library, new Samples.Source(Samples.tea(), Samples.knots()),
                new Samples.Writer("## Tea\n\nWater at **ninety** degrees [0:20]."), config.models());
        web = WebServer.start(config, library, jobs, Tls.context(config.keystore(), config.keystorePasswordFile(), config.ca()),
                Tls.certificateEnds(config.keystore(), config.keystorePasswordFile()));
        base = "https://localhost:" + web.port();
        ownerTls = Tls.context(pki.resolve("clients/tester.p12"), pki.resolve("clients/tester.pass"), tls.resolve("ca.pem"));
        owner = client(ownerTls);
    }

    @AfterAll
    static void stop() {
        web.stop();
    }

    private static void pki(String... arguments) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("scripts/pki"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), said);
    }

    private static HttpClient client(SSLContext context) {
        return HttpClient.newBuilder().sslContext(context).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10)).build();
    }

    private static HttpRequest.Builder page(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
    }

    private static HttpRequest.Builder api(String path) {
        return page(path).header("Sec-Fetch-Site", "same-origin").header("X-Ytsum", "1");
    }

    private static HttpRequest.Builder post(String json) {
        return api("/api/summaries").header("Origin", base).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    /** Asks for a summary and waits for it; gives it back as the API does. */
    private static JsonNode summarize(String json) throws Exception {
        HttpResponse<String> accepted = send(post(json));
        assertEquals(202, accepted.statusCode(), accepted.body());
        String id = Json.MAPPER.readTree(accepted.body()).path("id").asString();
        JsonNode summary = json(api("/api/summaries/" + id));
        for (int i = 0; i < 400 && !summary.path("status").asString().equals("done"); i++) {
            Thread.sleep(10);
            summary = json(api("/api/summaries/" + id));
        }
        return summary;
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return owner.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int status(HttpRequest.Builder request) throws Exception {
        return send(request).statusCode();
    }

    private static JsonNode json(HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = send(request);
        assertEquals(200, response.statusCode(), response.body());
        return Json.MAPPER.readTree(response.body());
    }

    @Test
    void servesThePageUnderAPolicyThatRunsOnlyItsOwnScript() throws Exception {
        HttpResponse<String> response = send(page("/"));
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("<script type=\"module\" src=\"/app.js\">"));
        String policy = response.headers().firstValue("Content-Security-Policy").orElseThrow();
        assertTrue(policy.contains("default-src 'none'") && policy.contains("script-src 'self';")
                && policy.contains("frame-ancestors 'none'"), policy);
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertEquals(List.of(200, 200, 200, 404, 404),
                List.of(status(page("/app.js")), status(page("/app.css")), status(page("/icon.svg")),
                        status(page("/../etc/passwd")), status(page("/app.js/..%2f..%2fpom.xml"))));
    }

    @Test
    void aClientThatDoesNotFinishItsRequestInTimeIsCutOff() throws Exception {
        try (Socket slow = ownerTls.getSocketFactory().createSocket("localhost", web.port())) {
            slow.setSoTimeout(10_000);
            slow.getOutputStream().write("POST /api/summaries HTTP/1.1\r\nHost: localhost\r\nContent-Le".getBytes(StandardCharsets.US_ASCII));
            slow.getOutputStream().flush();
            long began = System.nanoTime();
            // The end of the stream, or the connection reset: either way within seconds, where 10 would be a failure.
            int read;
            try {
                read = slow.getInputStream().read();
            } catch (SocketTimeoutException e) {
                throw new AssertionError("still open after 10 seconds", e);
            } catch (IOException closed) {
                read = -1;
            }
            assertEquals(-1, read);
            assertTrue(Duration.ofNanos(System.nanoTime() - began).toSeconds() < 8);
        }
        assertEquals(200, status(page("/")), "and the server goes on serving");
    }

    @Test
    void noOneWithoutTheRightCertificateGetsARequestIn() throws Exception {
        Path ca = dir.resolve("tls/ca.pem");
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        try (var in = Files.newInputStream(ca)) {
            trusted.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance("PKIX");
        trust.init(trusted);
        SSLContext none = SSLContext.getInstance("TLSv1.3");
        none.init(null, trust.getTrustManagers(), null);
        Path other = dir.resolve("other");
        SSLContext anotherAuthority = Tls.context(other.resolve("clients/intruder.p12"), other.resolve("clients/intruder.pass"), ca);
        // The server's own certificate comes from the right authority but is not one for a client.
        SSLContext serverAsClient = Tls.context(dir.resolve("tls/server.p12"), dir.resolve("tls/server.pass"), ca);

        for (SSLContext context : List.of(none, anotherAuthority, serverAsClient)) {
            HttpClient stranger = client(context);
            assertThrows(IOException.class, () -> stranger.send(page("/").build(), HttpResponse.BodyHandlers.ofString()));
        }
        SSLContext old = SSLContext.getInstance("TLSv1.2");
        old.init(null, trust.getTrustManagers(), null);
        HttpClient oldClient = HttpClient.newBuilder().sslContext(old)
                .sslParameters(new javax.net.ssl.SSLParameters(null, new String[] {"TLSv1.2"})).build();
        assertThrows(IOException.class, () -> oldClient.send(page("/").build(), HttpResponse.BodyHandlers.ofString()));
    }

    @Test
    void theApiAnswersOnlyItsOwnPage() throws Exception {
        String ask = "{\"video\":\"" + Samples.TEA + "\"}";
        assertEquals(List.of(403, 403, 403, 403, 403, 403, 405, 403, 200),
                List.of(status(page("/api/options")),
                        status(page("/api/options").header("X-Ytsum", "1")),
                        status(page("/api/options").header("Sec-Fetch-Site", "same-origin")),
                        status(page("/api/options").header("Sec-Fetch-Site", "cross-site").header("X-Ytsum", "1")),
                        status(api("/api/summaries").header("Origin", "https://elsewhere.example")
                                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(ask))),
                        status(api("/api/summaries").header("Origin", base).header("Content-Type", "text/plain")
                                .POST(HttpRequest.BodyPublishers.ofString(ask))),
                        status(api("/api/options").PUT(HttpRequest.BodyPublishers.noBody())),
                        // Another site may link to the page but not load its files into itself.
                        status(page("/app.js").header("Sec-Fetch-Site", "cross-site").header("Sec-Fetch-Dest", "script")),
                        status(page("/").header("Sec-Fetch-Site", "cross-site").header("Sec-Fetch-Mode", "navigate")
                                .header("Sec-Fetch-Dest", "document"))));
    }

    @Test
    void summarizesAVideoAndFindsItAgain() throws Exception {
        JsonNode summary = summarize("{\"video\":\"https://youtu.be/" + Samples.TEA
                + "\",\"model\":\"haiku\",\"effort\":\"low\",\"verbosity\":\"brief\",\"request\":\"How hot?\"}");
        String id = summary.path("id").asString();
        assertEquals(List.of("done", "## Tea\n\nWater at **ninety** degrees [0:20].", "haiku", "low", "brief", "How hot?",
                "Brewing oolong at home"),
                List.of(summary.path("status").asString(), summary.path("text").asString(), summary.path("model").asString(),
                        summary.path("effort").asString(), summary.path("verbosity").asString(),
                        summary.path("request").asString(), summary.path("video").path("title").asString()));

        JsonNode video = json(api("/api/videos/" + Samples.TEA));
        assertEquals("{\"s\":20,\"text\":\"Heat the water to ninety degrees.\"}", video.path("lines").get(1).toString());
        assertEquals(id, video.path("summaries").get(0).path("id").asString());

        JsonNode found = json(api("/api/history?in=transcript&q=%22ninety+degrees%22"));
        assertEquals(Samples.TEA, found.path("items").get(0).path("video").path("id").asString());
        JsonNode hit = found.path("items").get(0).path("hits").get(0);
        assertEquals(List.of(20, "[[44,58]]", false, true),
                List.of(hit.path("seconds").asInt(), hit.path("marks").toString(), hit.path("meaning").asBoolean(),
                        hit.path("summary").isNull()));
        // With nothing said about where to look, everything is searched: here a summary's words.
        JsonNode inSummary = json(api("/api/history?q=tea+ninety")).path("items").get(0).path("hits");
        assertEquals(id, inSummary.get(inSummary.size() - 1).path("summary").asString());
        assertEquals(0, json(api("/api/history?in=title&q=ninety")).path("items").size());
        assertEquals(0, json(api("/api/history?q=bowline&from=0&to=1")).path("items").size());
        assertEquals("Willow Kettle", json(api("/api/channels")).get(0).path("name").asString());
        JsonNode options = json(api("/api/options"));
        assertEquals("[\"opus\",\"haiku\"]", options.path("models").toString());
        // scripts/pki gives a server's certificate 825 days.
        long daysLeft = Duration.between(Instant.now(), Instant.parse(options.path("certificateEnds").asString())).toDays();
        assertTrue(daysLeft == 824 || daysLeft == 825, "days left: " + daysLeft);
    }

    @Test
    void removesASummaryAndAVideoForItsOwnPageOnly() throws Exception {
        String first = summarize("{\"video\":\"" + Samples.KNOTS + "\"}").path("id").asString();
        String second = summarize("{\"video\":\"" + Samples.KNOTS + "\"}").path("id").asString();
        HttpRequest.Builder summary = api("/api/summaries/" + first);
        assertEquals(List.of(403, 403, 200, 404, 404, 200),
                List.of(status(api("/api/summaries/" + first).DELETE()),
                        status(api("/api/summaries/" + first).header("Origin", "https://elsewhere.example").DELETE()),
                        status(api("/api/summaries/" + first).header("Origin", base).DELETE()),
                        status(summary),
                        status(api("/api/summaries/" + first).header("Origin", base).DELETE()),
                        status(api("/api/summaries/" + second))));
        assertEquals(List.of(403, 404, 200, 404, 404),
                List.of(status(api("/api/videos/" + Samples.KNOTS).DELETE()),
                        status(api("/api/videos/..%2F..%2Fx").header("Origin", base).DELETE()),
                        status(api("/api/videos/" + Samples.KNOTS).header("Origin", base).DELETE()),
                        status(api("/api/videos/" + Samples.KNOTS)),
                        status(api("/api/summaries/" + second))));
    }

    @Test
    void refusesWhatItCannotUse() throws Exception {
        assertEquals(List.of(400, 400, 400, 400, 400, 413, 404, 404, 404, 404, 400),
                List.of(status(post("{\"video\":\"https://example.com/watch?v=" + Samples.TEA + "\"}")),
                        status(post("{\"video\":\"" + Samples.TEA + "\",\"model\":\"--dangerously-skip-permissions\"}")),
                        status(post("{\"video\":\"" + Samples.TEA + "\",\"effort\":\"heroic\"}")),
                        status(post("{\"video\":\"" + Samples.TEA + "\",\"request\":\"" + "x".repeat(4001) + "\"}")),
                        status(post("not json")),
                        status(post("{\"video\":\"" + "x".repeat(70_000) + "\"}")),
                        status(api("/api/summaries/" + Samples.id(404))),
                        status(api("/api/summaries/..%2F..%2Fpom.xml")),
                        status(api("/api/videos/..%2F..%2Fx")),
                        status(api("/api/nothing")),
                        status(api("/api/history?offset=many"))));
    }
}
