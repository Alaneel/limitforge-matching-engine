package com.trading.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationCliTest {
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Path RULEBOOK = Path.of("examples", "rulebook").toAbsolutePath();
    private static final String CROSSING = """
        {
          "clients": [
            {"clientId":"BUYER","currencies":["SGD"],"positionCheck":false,"rating":1},
            {"clientId":"SELLER","currencies":["SGD"],"positionCheck":false,"rating":1}
          ],
          "instruments": [{"instrumentId":"SIA","currency":"SGD","lotSize":100}],
          "orders": [
            {"time":"10:00:00","orderId":"S1","instrumentId":"SIA","quantity":100,"clientId":"SELLER","type":"LIMIT","price":32.1000000000000000001,"side":"SELL"},
            {"time":"10:00:01","orderId":"B1","instrumentId":"SIA","quantity":100,"clientId":"BUYER","type":"LIMIT","price":32.1000000000000000001,"side":"BUY"}
          ]
        }
        """;

    @TempDir
    Path directory;

    @TempDir
    Path captures;

    @Test
    void explainReusesTheActualCloseAndChangingOnlyTheOpeningReferenceFlipsItsWinner() throws Exception {
        Path scenario = Path.of("examples", "auction-lab", "reference-at-close.json").toAbsolutePath();
        JsonNode report = explain(scenario);
        CliResult plain = invoke("--simulate", scenario.toString());
        assertEquals(0, plain.status(), plain.stderr());
        assertJsonEquals(JSON.readTree(plain.stdout()), report.required("simulation"));
        assertEquals(2, report.required("auctions").size());
        assertEquals("OPEN", report.at("/auctions/0/phase").textValue());
        assertEquals("ONLY_CANDIDATE", report.at("/auctions/0/decision/reason").textValue());
        assertEquals("CLOSE", report.at("/auctions/1/phase").textValue());
        assertEquals("SIA", report.at("/auctions/1/instrument").textValue());
        JsonNode close = report.at("/auctions/1/decision");
        assertJsonEquals(JSON.readTree("""
            {"referencePrice":32.00,"clearingPrice":31.90,"reason":"NEAREST_REFERENCE","candidates":[
              {"price":31.90,"buyQuantity":200,"sellQuantity":200,"matchedQuantity":200,"imbalance":0},
              {"price":32.40,"buyQuantity":200,"sellQuantity":200,"matchedQuantity":200,"imbalance":0}]}
            """), close);
        assertJsonEquals(close.required("clearingPrice"), report.at("/simulation/closePrices/SIA"));

        ObjectNode variant = (ObjectNode) JSON.readTree(scenario.toFile());
        for (int i : List.of(0, 1)) ((ObjectNode) variant.at("/orders/" + i)).put("price", new BigDecimal("32.30"));
        Path copy = directory.resolve("variant.json");
        JSON.writeValue(copy.toFile(), variant);
        JsonNode changed = explain(copy);
        assertJsonEquals(close.required("candidates"), changed.at("/auctions/1/decision/candidates"));
        assertJsonEquals(JSON.readTree("32.40"), changed.at("/simulation/closePrices/SIA"));
        assertEquals("NEAREST_REFERENCE", changed.at("/auctions/1/decision/reason").textValue());
        assertDirectoryContains("variant.json");
    }

    @Test
    void aOneSidedAuctionDoesNotInventAnOpeningPriceOrAnEmptyClosingAuction() throws Exception {
        JsonNode report = explain(RULEBOOK.resolve("opening-boundary/after.json"));
        assertEquals(1, report.required("auctions").size());
        JsonNode opening = report.at("/auctions/0/decision");
        assertEquals("NO_CROSS", opening.required("reason").textValue());
        assertTrue(opening.required("clearingPrice").isNull());
        assertEquals(0, opening.at("/candidates/0/matchedQuantity").intValue());
        assertEquals(100, opening.at("/candidates/0/sellQuantity").intValue());
        assertTrue(report.at("/simulation/openPrices/SIA").isMissingNode());
        assertFailure(invoke("--explain-auctions"), "Usage:");
        assertFailure(invoke("--explain-auctions", "not-a-file.json"), "INPUT_ERROR:");
        assertDirectoryContains();
    }

    private JsonNode explain(Path input) throws Exception {
        CliResult result = invoke("--explain-auctions", input.toString());
        assertEquals(0, result.status(), result.stderr());
        assertEquals("", result.stderr());
        return JSON.readTree(result.stdout());
    }

    @Test
    void aRejectedSellNeverContributesToTheClosingCurve() throws Exception {
        JsonNode report = explain(RULEBOOK.resolve("sell-reservation/after.json"));
        assertEquals("S2", report.at("/simulation/rejections/0/orderId").textValue());
        assertEquals(1, report.required("auctions").size());
        assertEquals("CLOSE", report.at("/auctions/0/phase").textValue());
        JsonNode curve = report.at("/auctions/0/decision");
        assertEquals("NO_CROSS", curve.required("reason").textValue());
        assertJsonEquals(JSON.readTree("""
            [{"price":32,"buyQuantity":100,"sellQuantity":0,"matchedQuantity":0,"imbalance":100},
             {"price":33,"buyQuantity":0,"sellQuantity":200,"matchedQuantity":0,"imbalance":200}]
            """), curve.required("candidates"));
        assertDirectoryContains();
    }

    @Test
    void openingComparisonReportsOnlyTheInputTimeFillPriceAndMissingOpeningPrint() throws Exception {
        Path lesson = RULEBOOK.resolve("opening-boundary");
        JsonNode report = compare(lesson.resolve("before.json"), lesson.resolve("after.json"));
        assertJsonEquals(JSON.readTree("""
            {"inputChanges":[{"path":"/orders/1/time","before":"09:29:59","after":"09:30:00"}],
             "outputChanges":[
               {"path":"/executions/0/price","before":32.20,"after":32.00},
               {"path":"/openPrices/SIA","before":32.20}
             ]}
            """), report);
        assertDirectoryContains();
    }

    @Test
    void reservationComparisonReplacesOnlyChangedLengthArraysInLexicalFieldOrder() throws Exception {
        Path lesson = RULEBOOK.resolve("sell-reservation");
        JsonNode before = JSON.readTree(lesson.resolve("expected-before.json").toFile());
        JsonNode after = JSON.readTree(lesson.resolve("expected-after.json").toFile());
        ObjectNode expected = (ObjectNode) JSON.readTree("""
            {"inputChanges":[{"path":"/orders/0/quantity","before":100,"after":200}]}
            """);
        ArrayNode outputs = expected.putArray("outputChanges");
        // These fixtures include the lost 100-share fill, S2 rejection and resulting positions.
        for (String field : List.of("executions", "positions", "rejections")) {
            ObjectNode change = outputs.addObject().put("path", "/" + field);
            change.set("before", before.required(field));
            change.set("after", after.required(field));
        }
        assertJsonEquals(expected, compare(lesson.resolve("before.json"), lesson.resolve("after.json")));
        assertDirectoryContains();
    }

    @Test
    void preservesA105BitUnscaledAuctionPriceInTheInputAndBothResults() throws Exception {
        String precise = "32.200000000000000000000000000001";
        Path before = RULEBOOK.resolve("opening-boundary/before.json");
        ObjectNode variant = (ObjectNode) JSON.readTree(before.toFile());
        ((ObjectNode) variant.at("/orders/1")).put("price", new BigDecimal(precise));
        Path after = directory.resolve("precise.json");
        JSON.writeValue(after.toFile(), variant);
        assertJsonEquals(JSON.readTree("""
            {"inputChanges":[{"path":"/orders/1/price","before":32.20,"after":PRICE}],
             "outputChanges":[{"path":"/executions/0/price","before":32.20,"after":PRICE},
                              {"path":"/openPrices/SIA","before":32.20,"after":PRICE}]}
            """.replace("PRICE", precise)), compare(before, after));
    }

    @Test
    void distinguishesAnIneffectiveBidEditFromARepresentationOnlyChange() throws Exception {
        Path before = directory.resolve("before.json");
        Path after = directory.resolve("after.json");
        // An incoming continuous bid pays the resting ask in both runs, even one decimal unit higher.
        String limit = "32.1000000000000000001";
        Files.writeString(before, CROSSING);
        Files.writeString(after, CROSSING.replace(limit + ",\"side\":\"BUY\"", "32.1000000000000000002,\"side\":\"BUY\""));
        assertJsonEquals(JSON.readTree("""
            {"inputChanges":[{"path":"/orders/1/price","before":32.1000000000000000001,"after":32.1000000000000000002}],
             "outputChanges":[]}
            """), compare(before, after));

        Files.writeString(after, CROSSING.replace(limit, limit + "0"));
        assertJsonEquals(JSON.readTree("{\"inputChanges\":[],\"outputChanges\":[]}"), compare(before, after));
        assertEquals(CROSSING, Files.readString(before));
        assertEquals(CROSSING.replace(limit, limit + "0"), Files.readString(after));
        assertDirectoryContains("before.json", "after.json");
    }

    @Test
    void comparisonInputFailuresIdentifyTheFileSideAndNeverPrintAPartialReport() throws Exception {
        Path good = RULEBOOK.resolve("opening-boundary/before.json");
        Path malformed = Files.writeString(directory.resolve("malformed.json"), "{");
        Path duplicate = Files.writeString(directory.resolve("duplicate.json"),
            CROSSING.replace("\"lotSize\":100", "\"lotSize\":200,\"lotSize\":100"));
        Path oversized = Files.writeString(directory.resolve("oversized.json"), " ".repeat(1_048_577));
        Path missing = directory.resolve("missing.json");
        assertFailure(invoke("--compare", good.toString(), malformed.toString()), "AFTER INVALID_JSON:");
        assertFailure(invoke("--compare", good.toString(), oversized.toString()), "AFTER REQUEST_TOO_LARGE:");
        assertFailure(invoke("--compare", good.toString(), missing.toString()), "AFTER INPUT_ERROR:");
        assertFailure(invoke("--compare", malformed.toString(), good.toString()), "BEFORE INVALID_JSON:");
        assertFailure(invoke("--compare", good.toString(), duplicate.toString()), "AFTER INVALID_JSON:");
        assertFailure(invoke("--simulate", duplicate.toString()), "INVALID_JSON:");
        assertDirectoryContains("malformed.json", "duplicate.json", "oversized.json");
    }

    @Test
    void emitsOnlyExactJsonFromAnOfflineFileWithoutCsvInputsOrReports() throws Exception {
        Path input = Files.writeString(directory.resolve("scenario.json"), CROSSING);
        CliResult first = invoke("--simulate", input.toString());
        CliResult second = invoke("--simulate", input.toString());

        assertEquals(0, first.status(), first.stderr());
        assertEquals("", first.stderr());
        assertEquals(first.stdout(), second.stdout());
        JsonNode result = JSON.readTree(first.stdout());
        assertEquals(1, result.path("executions").size());
        assertEquals(100, result.at("/executions/0/quantity").asInt());
        assertTrue(first.stdout().contains("\"price\":32.1000000000000000001"));
        assertEquals(2, result.path("positions").size());
        assertNoReportsOrLogFiles();
    }

    @Test
    void reportsInputAndContractErrorsOnStderrWithNonzeroStatus() throws Exception {
        Path malformed = Files.writeString(directory.resolve("malformed.json"), "{");
        Path emptyContract = Files.writeString(directory.resolve("empty.json"), "{}");
        Path oversized = Files.writeString(directory.resolve("oversized.json"), " ".repeat(1_048_577));
        assertFailure(invoke("--simulate", malformed.toString()), "INVALID_JSON:");
        assertFailure(invoke("--simulate", emptyContract.toString()), "INVALID_REQUEST:");
        assertFailure(invoke("--simulate", oversized.toString()), "REQUEST_TOO_LARGE:");
        assertFailure(invoke("--simulate", directory.resolve("missing.json").toString()), "INPUT_ERROR:");
        assertNoReportsOrLogFiles();
    }

    @Test
    void rejectsMissingExtraAndMisspelledArgumentsWithoutFallingBackToCsvMode() throws Exception {
        assertFailure(invoke("--simulate"), "Usage:");
        assertFailure(invoke("--simulate", "one.json", "two.json"), "Usage:");
        assertFailure(invoke("--simualte", "scenario.json"), "Usage:");
        assertFailure(invoke("unexpected.csv"), "Usage:");
        assertFailure(invoke("--compare"), "Usage:");
        assertFailure(invoke("--compare", "one.json"), "Usage:");
        assertFailure(invoke("--compare", "one.json", "two.json", "three.json"), "Usage:");
        assertNoReportsOrLogFiles();
    }

    @Test
    void classifiesNullJsonAndArrayEntriesAsInputErrorsThroughTheSharedOperation() throws Exception {
        List<String> inputs = List.of(
            "null",
            CROSSING.replace("\"clients\": [", "\"clients\": [null,"),
            CROSSING.replace("\"instruments\": [", "\"instruments\": [null,"),
            CROSSING.replace("\"orders\": [", "\"orders\": [null,")
        );
        List<String> codes = List.of("INVALID_REQUEST:", "INVALID_CLIENT:", "INVALID_INSTRUMENT:", "INVALID_ORDER:");
        for (int index = 0; index < inputs.size(); index++) {
            Path input = Files.writeString(directory.resolve("null-" + index + ".json"), inputs.get(index));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            int status = SimulationCli.run(new String[] {input.toString()},
                new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(errors, true, StandardCharsets.UTF_8));
            assertFailure(new CliResult(status, output.toString(StandardCharsets.UTF_8),
                errors.toString(StandardCharsets.UTF_8)), codes.get(index));
        }
        assertNoReportsOrLogFiles();
    }

    private static void assertFailure(CliResult result, String expectedCode) {
        assertEquals(2, result.status(), result.stderr());
        assertEquals("", result.stdout());
        assertTrue(result.stderr().startsWith(expectedCode), result.stderr());
        assertFalse(result.stderr().contains("Exception"), result.stderr());
    }

    private JsonNode compare(Path before, Path after) throws Exception {
        CliResult result = invoke("--compare", before.toString(), after.toString());
        assertEquals(0, result.status(), result.stderr());
        assertEquals("", result.stderr());
        return JSON.readTree(result.stdout());
    }

    private static void assertJsonEquals(JsonNode expected, JsonNode actual) {
        // Equal JSON numbers may be serialized as 32, 32.0 or 32.00; never round through double.
        assertTrue(expected.equals((a, b) -> a.isNumber() && b.isNumber()
            ? a.decimalValue().compareTo(b.decimalValue()) : (a.equals(b) ? 0 : 1), actual),
            () -> "Expected: " + expected + ", got: " + actual);
    }

    private void assertDirectoryContains(String... filenames) throws Exception {
        try (var files = Files.list(directory)) {
            assertEquals(Arrays.stream(filenames).sorted().toList(),
                files.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    private void assertNoReportsOrLogFiles() throws Exception {
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().startsWith("output_")
                || path.getFileName().toString().equals("logs")));
        }
    }

    private CliResult invoke(String... arguments) throws Exception {
        String classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(path -> Path.of(path).toAbsolutePath().toString())
            .collect(Collectors.joining(File.pathSeparator));
        List<String> command = new ArrayList<>(List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classpath, "com.trading.TradingApplication"
        ));
        command.addAll(List.of(arguments));
        // Don't wait on a process blocked on a full pipe (whole-array diff values can be large).
        Path output = captures.resolve("stdout");
        Path errors = captures.resolve("stderr");
        Process process = new ProcessBuilder(command).directory(directory.toFile())
            .redirectOutput(output.toFile()).redirectError(errors.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Offline command did not terminate");
            return new CliResult(
                process.exitValue(),
                Files.readString(output), Files.readString(errors)
            );
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private record CliResult(int status, String stdout, String stderr) {
    }
}
