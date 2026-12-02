package com.trading.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationComparisonTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void ignoresNumericScaleAndMemberOrderButPreservesExactDifferences() throws Exception {
        JsonNode report = report(
            "{\"price\":32.20,\"quantity\":100,\"precise\":32.1000000000000000001}",
            "{\"precise\":32.1000000000000000001,\"quantity\":1E2,\"price\":32.2}",
            "{\"position\":9007199254740993}",
            "{\"position\":9007199254740994}"
        );

        assertTrue(report.path("inputChanges").isEmpty());
        assertEquals(1, report.path("outputChanges").size());
        assertEquals("/position", report.at("/outputChanges/0/path").asText());
        assertEquals(new BigInteger("9007199254740993"), report.at("/outputChanges/0/before").bigIntegerValue());
        assertEquals(new BigInteger("9007199254740994"), report.at("/outputChanges/0/after").bigIntegerValue());

        byte[] exact = SimulationComparison.report(bytes("{}"), bytes("{}"),
            bytes("{\"price\":32.1000000000000000001}"), bytes("{\"price\":32.1000000000000000002}"));
        ObjectMapper decimalJson = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        JsonNode precise = decimalJson.readTree(exact);
        assertEquals(new BigDecimal("32.1000000000000000001"), precise.at("/outputChanges/0/before").decimalValue());
        assertEquals(new BigDecimal("32.1000000000000000002"), precise.at("/outputChanges/0/after").decimalValue());
    }

    @Test
    void distinguishesAbsentMembersFromExplicitNullAndSortsPaths() throws Exception {
        JsonNode report = report(
            "{\"z\":null,\"removed\":null,\"present\":1}",
            "{\"added\":null,\"present\":null,\"z\":null}", "{}", "{}"
        );

        JsonNode changes = report.path("inputChanges");
        assertEquals(3, changes.size());
        assertEquals("/added", changes.get(0).path("path").asText());
        assertFalse(changes.get(0).has("before"));
        assertTrue(changes.get(0).path("after").isNull());
        assertEquals("/present", changes.get(1).path("path").asText());
        assertTrue(changes.get(1).has("before"));
        assertTrue(changes.get(1).path("after").isNull());
        assertEquals("/removed", changes.get(2).path("path").asText());
        assertTrue(changes.get(2).path("before").isNull());
        assertFalse(changes.get(2).has("after"));
    }

    @Test
    void comparesEqualLengthArraysByPositionRatherThanFillIdentity() throws Exception {
        JsonNode report = report("{}", "{}",
            "{\"executions\":[{\"price\":32},{\"price\":33}]}",
            "{\"executions\":[{\"price\":33},{\"price\":32}]}"
        );

        JsonNode changes = report.path("outputChanges");
        assertEquals(2, changes.size());
        assertEquals("/executions/0/price", changes.get(0).path("path").asText());
        assertEquals("/executions/1/price", changes.get(1).path("path").asText());
    }

    @Test
    void reportsLengthChangesAsOneWholeArrayAndCanonicalizesInsertedValues() throws Exception {
        JsonNode report = report("{}", "{}",
            "{\"executions\":[{\"z\":1,\"a\":2}]}",
            "{\"executions\":[{\"a\":2,\"z\":1},null]}"
        );

        JsonNode changes = report.path("outputChanges");
        assertEquals(1, changes.size());
        assertEquals("/executions", changes.get(0).path("path").asText());
        assertEquals(1, changes.get(0).path("before").size());
        assertEquals(2, changes.get(0).path("after").size());
        assertTrue(changes.get(0).at("/after/1").isNull());

        byte[] first = SimulationComparison.report(bytes("{}"),
            bytes("{\"z\":{\"b\":2,\"a\":{\"d\":4,\"c\":3}},\"a\":[{\"y\":2,\"x\":1}]}"),
            bytes("{}"), bytes("{}"));
        byte[] reordered = SimulationComparison.report(bytes("{}"),
            bytes("{\"a\":[{\"x\":1,\"y\":2}],\"z\":{\"a\":{\"c\":3,\"d\":4},\"b\":2}}"),
            bytes("{}"), bytes("{}"));
        assertArrayEquals(first, reordered);
        assertTrue(new String(first, StandardCharsets.UTF_8).contains("\n"));
    }

    @Test
    void escapesJsonPointersAndUsesAnEmptyPointerForRootChanges() throws Exception {
        JsonNode report = report("{\"a/b\":{\"x~y\":1}}", "{\"a/b\":{\"x~y\":2}}", "null", "{}");

        assertEquals("/a~1b/x~0y", report.at("/inputChanges/0/path").asText());
        assertEquals("", report.at("/outputChanges/0/path").asText());
        assertTrue(report.at("/outputChanges/0/before").isNull());
        assertTrue(report.at("/outputChanges/0/after").isObject());
    }

    @Test
    void rejectsMalformedMissingDuplicateOrTrailingJsonDocuments() {
        for (String invalid : new String[]{"", " ", "{", "{} {}", "{\"a\":1,\"a\":2}"}) {
            assertThrows(IOException.class, () -> SimulationComparison.report(
                bytes(invalid), bytes("{}"), bytes("{}"), bytes("{}")));
            assertThrows(IOException.class, () -> SimulationComparison.report(
                bytes("{}"), bytes("{}"), bytes("{}"), bytes(invalid)));
        }
        assertThrows(IOException.class, () -> SimulationComparison.report(
            null, bytes("{}"), bytes("{}"), bytes("{}")));
    }

    private static JsonNode report(String beforeInput, String afterInput, String beforeOutput, String afterOutput)
        throws IOException {
        return JSON.readTree(SimulationComparison.report(
            bytes(beforeInput), bytes(afterInput), bytes(beforeOutput), bytes(afterOutput)));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
