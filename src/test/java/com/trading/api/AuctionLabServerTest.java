package com.trading.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.math.BigDecimal;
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
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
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
    void exactDecimalViewKeepsOppositeSidesOfTheMidpointDistinct() throws Exception {
        for (String[] example : List.of(
            new String[] {"32.149999999999999999999999999999", "31.90", "NEAREST_REFERENCE"},
            new String[] {"32.150000000000000000000000000001", "32.40", "NEAREST_REFERENCE"},
            new String[] {"32.15", "32.40", "HIGHEST_PRICE"}
        )) {
            ObjectNode input = requestFor(corpus().path("request"), example[0], "32.40");
            for (JsonNode order : input.path("orders")) assertTrue(order.path("price").isTextual());
            String body = JSON.writeValueAsString(input);
            HttpResponse<String> response = postAt("/auction-lab/run-view", body, "application/json", server.origin());
            assertEquals(200, response.statusCode(), response.body());
            JsonNode report = JSON.readTree(response.body());
            assertPriceAndQuantityTypes(report, true);
            JsonNode opening = report.at("/auctions/0/decision");
            JsonNode closing = report.at("/auctions/1/decision");
            assertEquals(example[0], opening.path("clearingPrice").asText());
            assertEquals(example[0], opening.at("/candidates/0/price").asText());
            assertEquals(example[0], closing.path("referencePrice").asText());
            assertEquals(example[1], closing.path("clearingPrice").asText());
            assertEquals(example[2], closing.path("reason").asText());
            assertEquals("31.90", closing.at("/candidates/0/price").asText());
            assertEquals("32.40", closing.at("/candidates/1/price").asText());
            assertEquals(example[0], report.at("/simulation/openPrices/SIA").asText());
            assertEquals(example[1], report.at("/simulation/closePrices/SIA").asText());
            assertEquals(example[0], report.at("/simulation/executions/0/price").asText());
            assertEquals(example[1], report.at("/simulation/executions/1/price").asText());
            assertEquals(100, report.at("/simulation/executions/0/quantity").asInt());
            assertEquals(200, report.at("/simulation/executions/1/quantity").asInt());
            assertEquals(300, report.at("/simulation/positions/0/netPosition").asInt());
            assertEquals(-300, report.at("/simulation/positions/1/netPosition").asInt());

            // The isolated view writer must not change the existing local route,
            // CLI explanation, or ordinary simulation JSON numeric contract.
            HttpResponse<String> legacyResponse = post(body, "application/json", server.origin());
            assertEquals(200, legacyResponse.statusCode(), legacyResponse.body());
            JsonNode legacy = JSON.readTree(legacyResponse.body());
            assertPriceAndQuantityTypes(legacy, false);
            assertEquals(0, new BigDecimal(example[0]).compareTo(
                legacy.at("/auctions/1/decision/referencePrice").decimalValue()));
            assertEquals(legacy, JSON.readTree(SimulationServer.explainAuctions(body.getBytes(StandardCharsets.UTF_8))));
            JsonNode ordinary = JSON.readTree(SimulationServer.simulateJson(body.getBytes(StandardCharsets.UTF_8)));
            assertEquals(legacy.path("simulation"), ordinary);
        }
    }

    @Test
    void decimalStringsRetainCompactExponentNotationFromBigDecimalToString() throws Exception {
        ObjectNode input = requestFor(corpus().path("request"), "1E-10000", "32.40");
        HttpResponse<String> response = postAt("/auction-lab/run-view", JSON.writeValueAsString(input),
            "application/json", null);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode report = JSON.readTree(response.body());
        assertEquals("1E-10000", report.at("/auctions/1/decision/referencePrice").asText());
        assertEquals("1E-10000", report.at("/simulation/executions/0/price").asText());
        assertTrue(response.body().length() < 10_000, "The view must not expand decimal exponents");
        assertPriceAndQuantityTypes(report, true);
    }

    @Test
    void everyBundledReplayMatchesTheCompleteLiveDecimalView() throws Exception {
        JsonNode examples = corpus();
        assertEquals(5, examples.path("presets").size());
        for (JsonNode preset : examples.path("presets")) {
            ObjectNode input = requestFor(examples.path("request"), preset.path("opening").textValue(),
                preset.path("bid").textValue());
            HttpResponse<String> response = postAt("/auction-lab/run-view", JSON.writeValueAsString(input),
                "application/json", server.origin());
            assertEquals(200, response.statusCode(), preset.path("id").asText() + ": " + response.body());
            JsonNode actual = JSON.readTree(response.body());
            assertPriceAndQuantityTypes(actual, true);
            assertEquals(preset.path("report"), actual, preset.path("id").asText());
        }
    }

    @Test
    void sharesBoundedInputAndSchemaErrorsWithTheOrdinaryApi() throws Exception {
        for (String path : List.of("/auction-lab/run", "/auction-lab/run-view")) {
            assertError(postAt(path, "{", "application/json", null), 400, "INVALID_JSON");
            assertError(postAt(path, "{}", "application/json", null), 400, "INVALID_REQUEST");
            assertError(postAt(path, "null", "application/json", null), 400, "INVALID_REQUEST");
            assertError(postAt(path, SCENARIO, "text/plain", null), 415, "UNSUPPORTED_MEDIA_TYPE");
            assertError(postAt(path, " ".repeat(1_048_577), "application/json", null), 413, "REQUEST_TOO_LARGE");
        }
    }

    @Test
    void rejectsForeignOrAmbiguousOriginsWithoutCors() throws Exception {
        for (String origin : List.of("https://evil.example", "null", "http://localhost:" + server.port(),
            server.origin() + "/", "http://127.0.0.1:" + (server.port() == 65_535 ? 1 : server.port() + 1))) {
            for (String path : List.of("/auction-lab/run", "/auction-lab/run-view")) {
                HttpResponse<String> response = postAt(path, SCENARIO, "application/json", origin);
                assertError(response, 403, "FORBIDDEN_ORIGIN");
                assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            }
        }
        for (String path : List.of("/auction-lab/run", "/auction-lab/run-view")) {
            HttpRequest duplicate = request(path).header("Content-Type", "application/json")
                .header("Origin", server.origin()).header("Origin", "https://evil.example")
                .POST(HttpRequest.BodyPublishers.ofString(SCENARIO)).build();
            assertError(client.send(duplicate, HttpResponse.BodyHandlers.ofString()), 403, "FORBIDDEN_ORIGIN");
        }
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
            "/auction-lab/index.html?file=pom.xml", "/auction-lab/run-view/extra", "/auction-lab/run%2dview",
            "/api/v1/simulations")) {
            assertEquals(404, get(path).statusCode(), path);
        }
        for (String path : List.of("/auction-lab/run", "/auction-lab/run-view")) {
            HttpResponse<String> run = get(path);
            assertEquals(405, run.statusCode());
            assertEquals("POST", run.headers().firstValue("Allow").orElseThrow());
            HttpResponse<String> options = client.send(request(path)
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, options.statusCode());
            assertTrue(options.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        }
        HttpResponse<String> asset = client.send(request("/auction-lab/index.html")
            .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, asset.statusCode());
        assertEquals("GET", asset.headers().firstValue("Allow").orElseThrow());
    }

    @Test
    void ordinaryApiDoesNotExposeTheOptInLab() throws Exception {
        try (SimulationServer.RunningServer ordinary = SimulationServer.create(0)) {
            ordinary.start();
            for (String path : List.of("/auction-lab/index.html", "/auction-lab/mode.json", "/auction-lab/run", "/auction-lab/run-view")) {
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
        return postAt("/auction-lab/run", body, contentType, origin);
    }

    private HttpResponse<String> postAt(String path, String body, String contentType, String origin) throws Exception {
        HttpRequest.Builder builder = request(path).header("Content-Type", contentType);
        if (origin != null) builder.header("Origin", origin);
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode corpus() throws Exception {
        try (var input = AuctionLabServerTest.class.getResourceAsStream("/auction-lab/examples.json")) {
            assertNotNull(input);
            return JSON.readTree(input);
        }
    }

    private static ObjectNode requestFor(JsonNode base, String opening, String bid) {
        ObjectNode request = base.deepCopy();
        for (JsonNode order : request.path("orders")) {
            assertTrue(order.path("price").isTextual(), "The bundled form base must retain decimal strings");
            if (List.of("OS", "OB").contains(order.path("orderId").asText())) {
                ((ObjectNode) order).put("price", opening);
            } else if ("CB".equals(order.path("orderId").asText())) {
                ((ObjectNode) order).put("price", bid);
            }
        }
        return request;
    }

    private static void assertPriceAndQuantityTypes(JsonNode report, boolean textual) {
        JsonNode simulation = report.path("simulation");
        for (JsonNode execution : simulation.path("executions")) {
            assertPriceType(execution.path("price"), textual);
            assertTrue(execution.path("quantity").isIntegralNumber());
        }
        for (JsonNode position : simulation.path("positions")) {
            assertTrue(position.path("netPosition").isIntegralNumber());
        }
        for (String field : List.of("openPrices", "closePrices")) {
            for (JsonNode price : simulation.path(field)) assertPriceType(price, textual);
        }
        for (JsonNode auction : report.path("auctions")) {
            JsonNode decision = auction.path("decision");
            assertPriceType(decision.path("referencePrice"), textual);
            assertPriceType(decision.path("clearingPrice"), textual);
            for (JsonNode candidate : decision.path("candidates")) {
                assertPriceType(candidate.path("price"), textual);
                for (String field : List.of("buyQuantity", "sellQuantity", "matchedQuantity", "imbalance")) {
                    assertTrue(candidate.path(field).isIntegralNumber(), field);
                }
            }
        }
    }

    private static void assertPriceType(JsonNode price, boolean textual) {
        assertTrue(price.isNull() || (textual ? price.isTextual() : price.isNumber()), price.toString());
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
