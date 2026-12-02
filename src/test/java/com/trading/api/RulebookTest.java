package com.trading.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The files linked from the README are the test inputs, not copies of them. */
class RulebookTest {
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    @Test
    void anUnfilledAskCanPreventALaterSale() throws Exception {
        checkPair("sell-reservation", 0, "quantity", IntNode.valueOf(100), IntNode.valueOf(200));
    }

    @Test
    void theOpeningBoundaryChangesPriceButNotExecutionTime() throws Exception {
        checkPair("opening-boundary", 1, "time", TextNode.valueOf("09:29:59"), TextNode.valueOf("09:30:00"));
    }

    private static void checkPair(String name, int order, String field, JsonNode from, JsonNode to)
        throws Exception {
        Path dir = Path.of("examples", "rulebook", name);
        JsonNode baseline = JSON.readTree(dir.resolve("before.json").toFile());
        JsonNode variant = JSON.readTree(dir.resolve("after.json").toFile());
        String path = "/orders/" + order + "/" + field;
        assertEquals(from, baseline.at(path), name + ": incorrect baseline at " + path);
        assertNotEquals(from, to);
        JsonNode prediction = baseline.deepCopy();
        ((ObjectNode) prediction.at("/orders/" + order)).set(field, to);
        assertEquals(prediction, variant, name + ": only " + path + " may change");

        JsonNode before = replay(dir, "before");
        JsonNode after = replay(dir, "after");
        assertNotEquals(before, after, name + ": the intervention should have an observable effect");
        System.out.printf("%s: %s %s -> %s%n  before: %s%n  after:  %s%n",
            name, path, from, to, before, after);
    }

    private static JsonNode replay(Path dir, String side) throws Exception {
        Path input = dir.resolve(side + ".json");
        JsonNode expected = JSON.readTree(dir.resolve("expected-" + side + ".json").toFile());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (PrintStream stdout = new PrintStream(output, true, StandardCharsets.UTF_8);
             PrintStream stderr = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            int status = SimulationCli.run(new String[]{input.toString()}, stdout, stderr);
            assertEquals(0, status, () -> input + ": " + errors.toString(StandardCharsets.UTF_8));
        }
        JsonNode result = JSON.readTree(output.toByteArray());
        assertEquals(expected, result, input + ": actual engine result differs from the published example");
        return result;
    }
}
