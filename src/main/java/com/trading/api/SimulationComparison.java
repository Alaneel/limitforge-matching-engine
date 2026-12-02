package com.trading.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Compares actual requests and engine responses without evaluating matching rules.
 * Equal-length arrays are compared by position, not by order or fill identity.
 * A length change is represented as one change to the complete array.
 */
final class SimulationComparison {
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private SimulationComparison() {
    }

    static byte[] report(
        byte[] beforeInput,
        byte[] afterInput,
        byte[] beforeOutput,
        byte[] afterOutput
    ) throws IOException {
        JsonNode inputBefore = read(beforeInput);
        JsonNode inputAfter = read(afterInput);
        JsonNode outputBefore = read(beforeOutput);
        JsonNode outputAfter = read(afterOutput);
        ObjectNode report = JSON.createObjectNode();
        ArrayNode inputChanges = report.putArray("inputChanges");
        ArrayNode outputChanges = report.putArray("outputChanges");
        compare(inputBefore, inputAfter, "", inputChanges);
        compare(outputBefore, outputAfter, "", outputChanges);
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report);
    }

    private static JsonNode read(byte[] document) throws IOException {
        if (document == null) {
            throw new IOException("A comparison document is missing");
        }
        JsonNode value = JSON.readTree(document);
        if (value == null || value.isMissingNode()) {
            throw new IOException("A comparison document must contain one JSON value");
        }
        return value;
    }

    private static void compare(JsonNode before, JsonNode after, String path, ArrayNode changes) {
        // Java null means an absent object member; NullNode is an explicit JSON null.
        if (before == null || after == null) {
            if (before != after) addChange(before, after, path, changes);
            return;
        }
        if (before.isNumber() && after.isNumber()) {
            if (before.decimalValue().compareTo(after.decimalValue()) != 0) {
                addChange(before, after, path, changes);
            }
            return;
        }
        if (before.isObject() && after.isObject()) {
            SortedSet<String> fields = fieldNames(before);
            fields.addAll(fieldNames(after));
            for (String field : fields) {
                compare(before.get(field), after.get(field), path + "/" + escape(field), changes);
            }
            return;
        }
        if (before.isArray() && after.isArray()) {
            if (before.size() != after.size()) {
                addChange(before, after, path, changes);
            } else {
                for (int index = 0; index < before.size(); index++) {
                    compare(before.get(index), after.get(index), path + "/" + index, changes);
                }
            }
            return;
        }
        if (!before.equals(after)) addChange(before, after, path, changes);
    }

    private static void addChange(JsonNode before, JsonNode after, String path, ArrayNode changes) {
        ObjectNode change = changes.addObject();
        change.put("path", path);
        if (before != null) change.set("before", canonical(before));
        if (after != null) change.set("after", canonical(after));
    }

    /** Sort inserted compound values as well as the paths used to find changes. */
    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            ObjectNode object = JSON.createObjectNode();
            for (String field : fieldNames(value)) {
                object.set(field, canonical(value.get(field)));
            }
            return object;
        }
        if (value.isArray()) {
            ArrayNode array = JSON.createArrayNode();
            for (JsonNode entry : value) array.add(canonical(entry));
            return array;
        }
        return value;
    }

    private static SortedSet<String> fieldNames(JsonNode value) {
        SortedSet<String> names = new TreeSet<>();
        value.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String escape(String field) {
        return field.replace("~", "~0").replace("/", "~1");
    }
}
