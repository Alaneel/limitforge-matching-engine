package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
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
    private static final ObjectMapper JSON = new ObjectMapper();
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
        Process process = new ProcessBuilder(command).directory(directory.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Offline command did not terminate");
            return new CliResult(
                process.exitValue(),
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8),
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)
            );
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private record CliResult(int status, String stdout, String stderr) {
    }
}
