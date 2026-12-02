package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuctionLabServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCENARIO = """
        {
          "clients":[
            {"clientId":"BUYER","currencies":["SGD"],"positionCheck":false,"rating":1},
            {"clientId":"SELLER","currencies":["SGD"],"positionCheck":false,"rating":1}
          ],
          "instruments":[{"instrumentId":"SIA","currency":"SGD","lotSize":100}],
          "orders":[
            {"time":"09:00:00","orderId":"S1","instrumentId":"SIA","quantity":100,"clientId":"SELLER","type":"LIMIT","price":32.10,"side":"SELL"},
            {"time":"09:00:01","orderId":"B1","instrumentId":"SIA","quantity":100,"clientId":"BUYER","type":"LIMIT","price":32.10,"side":"BUY"}
          ]
        }
        """;

    @TempDir
    Path directory;

    private AuctionLabServer.RunningServer server;
    private HttpClient client;

    @BeforeEach
    void start() throws Exception {
        server = AuctionLabServer.create(0);
        server.start();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
            server.close(); // Shutdown hooks and an explicit close may race.
        }
    }

    @Test
    void servesOnlyPackagedCanonicalAssetsAndGeneratedLiveMode() throws Exception {
        assertEquals("127.0.0.1", AuctionLabServer.authorityFor(80));
        assertEquals("127.0.0.1:8081", AuctionLabServer.authorityFor(8081));
        assertTrue(server.port() > 0);
        assertEquals("http://127.0.0.1:" + server.port(), server.origin());
        for (String file : List.of("index.html", "lab.js", "style.css", "examples.json")) {
            HttpResponse<byte[]> response = client.send(request("/auction-lab/" + file).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode(), file);
            try (var expected = getClass().getResourceAsStream("/auction-lab/" + file)) {
                assertNotNull(expected, file + " must be packaged by Maven");
                assertArrayEquals(expected.readAllBytes(), response.body(), file);
            }
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertTrue(response.headers().firstValue("Content-Security-Policy").isPresent());
            assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        }
        HttpResponse<String> mode = get("/auction-lab/mode.json");
        assertEquals(200, mode.statusCode());
        assertEquals(JSON.readTree("{\"mode\":\"live\"}"), JSON.readTree(mode.body()));
    }

    @Test
    void evaluatesTheActualSharedAuctionOperation() throws Exception {
        HttpResponse<String> response = post(SCENARIO, "application/json", server.origin());
        assertEquals(200, response.statusCode(), response.body());
        JsonNode report = JSON.readTree(response.body());
        assertEquals(JSON.readTree(SimulationServer.explainAuctions(SCENARIO.getBytes(StandardCharsets.UTF_8))), report);
        assertEquals(1, report.path("simulation").path("executions").size());
        assertEquals("OPEN", report.path("auctions").get(0).path("phase").asText());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        // Origin-less local tools are allowed; they still undergo Host and JSON checks.
        assertEquals(200, post(SCENARIO, "application/json", null).statusCode());
    }

    @Test
    void sharesBoundedInputAndSchemaErrorsWithTheOrdinaryApi() throws Exception {
        assertError(post("{", "application/json", null), 400, "INVALID_JSON");
        assertError(post("{}", "application/json", null), 400, "INVALID_REQUEST");
        assertError(post("null", "application/json", null), 400, "INVALID_REQUEST");
        assertError(post(SCENARIO, "text/plain", null), 415, "UNSUPPORTED_MEDIA_TYPE");
        assertError(post(" ".repeat(1_048_577), "application/json", null), 413, "REQUEST_TOO_LARGE");
    }

    @Test
    void rejectsForeignOrAmbiguousOriginsWithoutCors() throws Exception {
        for (String origin : List.of("https://evil.example", "null", "http://localhost:" + server.port(),
            server.origin() + "/", "http://127.0.0.1:" + (server.port() == 65_535 ? 1 : server.port() + 1))) {
            HttpResponse<String> response = post(SCENARIO, "application/json", origin);
            assertError(response, 403, "FORBIDDEN_ORIGIN");
            assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        }
        HttpRequest duplicate = request("/auction-lab/run").header("Content-Type", "application/json")
            .header("Origin", server.origin()).header("Origin", "https://evil.example")
            .POST(HttpRequest.BodyPublishers.ofString(SCENARIO)).build();
        assertError(client.send(duplicate, HttpResponse.BodyHandlers.ofString()), 403, "FORBIDDEN_ORIGIN");
    }

    @Test
    void rejectsNonCanonicalHostsAndWrongPortsWithoutResolvingNames() throws Exception {
        for (String authority : List.of("evil.example:" + server.port(), "localhost:" + server.port(),
            "127.0.0.1", "127.0.0.1:0", "127.0.0.2:" + server.port())) {
            assertTrue(rawRequest("Host: " + authority + "\r\n").startsWith("HTTP/1.1 400"), authority);
        }
        assertTrue(rawRequest("Host: 127.0.0.1:" + server.port() + "\r\n").startsWith("HTTP/1.1 200"));
        assertTrue(rawRequest("Host: 127.0.0.1:" + server.port()
            + "\r\nHost: evil.example\r\n").startsWith("HTTP/1.1 400"));
    }

    @Test
    void rejectsNonAllowlistedPathsAndMethods() throws Exception {
        for (String path : List.of("/", "/auction-lab/", "/auction-lab/pom.xml", "/auction-lab/../pom.xml",
            "/auction-lab/%2e%2e/pom.xml", "/auction-lab/%69ndex.html", "/auction-lab/index.html/extra",
            "/auction-lab/index.html?file=pom.xml", "/api/v1/simulations")) {
            assertEquals(404, get(path).statusCode(), path);
        }
        HttpResponse<String> run = get("/auction-lab/run");
        assertEquals(405, run.statusCode());
        assertEquals("POST", run.headers().firstValue("Allow").orElseThrow());
        HttpResponse<String> options = client.send(request("/auction-lab/run")
            .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, options.statusCode());
        assertTrue(options.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        HttpResponse<String> asset = client.send(request("/auction-lab/index.html")
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, asset.statusCode());
        assertEquals("GET", asset.headers().firstValue("Allow").orElseThrow());
    }

    @Test
    void ordinaryApiDoesNotExposeTheOptInLab() throws Exception {
        try (SimulationServer.RunningServer ordinary = SimulationServer.create(0)) {
            ordinary.start();
            for (String path : List.of("/auction-lab/index.html", "/auction-lab/mode.json", "/auction-lab/run")) {
                HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + ordinary.port() + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(404, response.statusCode(), path);
            }
        }
    }

    @Test
    void rejectsInvalidLauncherArgumentsWithoutStartingAnything() {
        for (String[] args : List.of(new String[] {"-1"}, new String[] {"65536"}, new String[] {""},
            new String[] {"not-a-port"}, new String[] {"0", "extra"})) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            int status = AuctionLabServer.run(args, new PrintStream(output), new PrintStream(errors));
            assertEquals(2, status);
            assertEquals("", output.toString(StandardCharsets.UTF_8));
            assertTrue(errors.toString(StandardCharsets.UTF_8).startsWith("Usage:"));
        }
    }

    @Test
    void launcherPrintsActualEphemeralUrlOnlyAndShutsDownCleanly() throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(path -> Path.of(path).toAbsolutePath().toString()).collect(Collectors.joining(File.pathSeparator));
        List<String> command = new ArrayList<>(List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Dapi.bind=0.0.0.0", "-cp", classpath, "com.trading.TradingApplication", "--auction-lab"
        ));
        Path output = directory.resolve("stdout.txt");
        Path errors = directory.resolve("stderr.txt");
        Process process = new ProcessBuilder(command).directory(directory.toFile())
            .redirectOutput(output.toFile()).redirectError(errors.toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            String text;
            do {
                text = Files.readString(output);
                if (text.endsWith(System.lineSeparator()) || !process.isAlive()) break;
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            assertTrue(process.isAlive(), Files.readString(errors));
            assertTrue(text.matches("http://127\\.0\\.0\\.1:[1-9][0-9]*/auction-lab/index\\.html\\R"), text);
            URI url = URI.create(text.strip());
            HttpResponse<String> mode = client.send(HttpRequest.newBuilder(url.resolve("mode.json")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, mode.statusCode());
            assertEquals("live", JSON.readTree(mode.body()).path("mode").asText());
            assertEquals("", Files.readString(errors));
            assertFalse(Files.exists(directory.resolve("logs")));
            process.destroy();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Lab did not stop after termination");
            assertEquals(text, Files.readString(output));
            assertEquals("", Files.readString(errors));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(server.origin() + path)).timeout(Duration.ofSeconds(5));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String body, String contentType, String origin) throws Exception {
        HttpRequest.Builder builder = request("/auction-lab/run").header("Content-Type", contentType);
        if (origin != null) builder.header("Origin", origin);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private String rawRequest(String hostHeaders) throws Exception {
        try (Socket socket = new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), server.port())) {
            socket.setSoTimeout(5000);
            String request = "GET /auction-lab/mode.json HTTP/1.1\r\n" + hostHeaders + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, JSON.readTree(response.body()).at("/error/code").asText(), response.body());
    }
}
