package limitforge.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import limitforge.core.BookLevel;
import limitforge.core.Event;
import limitforge.core.OrderView;
import limitforge.core.Side;
import limitforge.core.Venue;

/**
 * Checks an {@code expect:} block against the venue. Event-based keys ({@code trades},
 * {@code rejects}, {@code events}) look at the events since the previous {@code expect}; state keys
 * look at the venue now. Objects match when every field you wrote matches; lists of trades and
 * rejects must match in length too.
 */
final class Expectations {
    static final Set<String> KEYS = Set.of(
        "trades", "rejects", "events", "orders", "book", "phase", "positions", "auction", "indication", "stats", "noTrades",
        "day");

    /** Short names accepted in expectations, mapped to event / snapshot field names. */
    private static final Map<String, String> ALIASES = Map.ofEntries(
        Map.entry("qty", "quantity"), Map.entry("cum", "cumQty"), Map.entry("leaves", "leavesQty"),
        Map.entry("avgPx", "avgPrice"), Map.entry("tif", "timeInForce"), Map.entry("type", "type"),
        Map.entry("ahead", "queueAhead"), Map.entry("paired", "pairedQty"), Map.entry("surplus", "surplusQty"),
        Map.entry("side", "side"), Map.entry("id", "clOrdId"), Map.entry("by", "participant"),
        Map.entry("open", "openPrice"), Map.entry("close", "closePrice"), Map.entry("display", "displayQty"), Map.entry("min", "minQty"),
        Map.entry("expire", "expireTime"), Map.entry("stop", "stopPrice"), Map.entry("busted", "bustedQty"),
        Map.entry("trade", "tradeId"));

    /** Fields holding enum constants, where case, spaces and hyphens are not significant. */
    private static final Set<String> ENUM_FIELDS = Set.of(
        "type", "status", "side", "orderType", "timeInForce", "reason", "code", "phase", "auction", "rule",
        "surplusSide", "liquidity", "aggressor", "responseTo");

    private Expectations() {
    }

    record Failure(String path, String message, Set<OrderView> orders) {
    }

    static List<Failure> check(JsonNode spec, Venue venue, List<Event> window) {
        List<Failure> failures = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = spec.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode expected = entry.getValue();
            switch (entry.getKey()) {
                case "trades" -> checkList("trades", expected, ofType(window, Event.Trade.class), failures, venue);
                case "day" -> {
                    boolean same = expected.isNumber() ? expected.asDouble() == venue.day()
                        : expected.asText().trim().equals(Integer.toString(venue.day()));
                    if (!same) {
                        failures.add(new Failure("day", "expected trading day " + expected + ", it is day " + venue.day(),
                            Set.of()));
                    }
                }
                case "noTrades" -> {
                    List<ObjectNode> trades = ofType(window, Event.Trade.class);
                    if (expected.asBoolean(true) && !trades.isEmpty()) {
                        failures.add(new Failure("noTrades", "expected no trades, got " + trades.size() + ": "
                            + summarise(trades), Set.of()));
                    }
                }
                case "rejects" -> checkList("rejects", expected, ofType(window, Event.OrderRejected.class), failures, venue);
                case "events" -> checkEvents(expected, window, failures);
                case "orders" -> checkOrders(expected, venue, failures);
                case "book" -> checkBook(expected, venue, failures);
                case "phase" -> perSymbol(expected, venue, failures, "phase", (symbol, value, path) -> {
                    String actual = venue.phase(symbol).name();
                    if (!actual.equalsIgnoreCase(value.asText())) {
                        failures.add(new Failure(path, "expected " + value.asText() + ", got " + actual, Set.of()));
                    }
                });
                case "positions" -> checkPositions(expected, venue, failures);
                case "auction" -> perSymbol(expected, venue, failures, "auction", (symbol, value, path) ->
                    matchObject(path, value, venue.lastAuction(symbol) == null ? null : Json.event(venue.lastAuction(symbol)),
                        failures, "no auction has run"));
                case "indication" -> perSymbol(expected, venue, failures, "indication", (symbol, value, path) -> {
                    Event.AuctionIndication indication = venue.lastIndication(symbol);
                    // An indication without a price announces that the book no longer crosses.
                    boolean current = indication != null && indication.price() != null && venue.phase(symbol).isCall();
                    matchObject(path, value, current ? Json.event(indication) : null, failures,
                        "no indicative price: the book does not cross, or no call phase is running");
                });
                case "stats" -> perSymbol(expected, venue, failures, "stats", (symbol, value, path) ->
                    matchObject(path, value, (ObjectNode) Json.toNode(venue.stats(symbol)), failures, ""));
                default -> failures.add(new Failure(entry.getKey(), "unknown expectation", Set.of()));
            }
        }
        return failures;
    }

    // ------------------------------------------------------------------ lists of events

    private static void checkList(String name, JsonNode expected, List<ObjectNode> actual, List<Failure> failures, Venue venue) {
        if (!expected.isArray()) {
            failures.add(new Failure(name, "expected a list", Set.of()));
            return;
        }
        if (expected.size() != actual.size()) {
            failures.add(new Failure(name, "expected " + expected.size() + " since the previous expect, got " + actual.size()
                + (actual.isEmpty() ? "" : ": " + summarise(actual)), Set.of()));
            return;
        }
        for (int i = 0; i < expected.size(); i++) {
            matchObject(name + "[" + i + "]", expected.get(i), actual.get(i), failures, "");
        }
    }

    private static void checkEvents(JsonNode expected, List<Event> window, List<Failure> failures) {
        if (!expected.isArray()) {
            failures.add(new Failure("events", "expected a list", Set.of()));
            return;
        }
        int from = 0;
        for (int i = 0; i < expected.size(); i++) {
            JsonNode pattern = expected.get(i);
            boolean found = false;
            while (from < window.size()) {
                ObjectNode candidate = Json.event(window.get(from++));
                List<Failure> trial = new ArrayList<>();
                matchObject("", pattern, candidate, trial, "");
                if (trial.isEmpty()) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                failures.add(new Failure("events[" + i + "]", "no event matching " + Json.write(pattern)
                    + " after the previous match (events in order)", Set.of()));
                return;
            }
        }
    }

    // ------------------------------------------------------------------ state

    private static void checkOrders(JsonNode expected, Venue venue, List<Failure> failures) {
        for (Iterator<Map.Entry<String, JsonNode>> it = expected.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            String path = "orders." + entry.getKey();
            OrderView order;
            try {
                order = findOrder(venue, entry.getKey());
            } catch (IllegalArgumentException e) {
                failures.add(new Failure(path, e.getMessage(), Set.of()));
                continue;
            }
            if (order == null) {
                failures.add(new Failure(path, "no accepted order has this client order id (was it rejected?)", Set.of()));
                continue;
            }
            JsonNode value = entry.getValue();
            if (value.isTextual()) {
                value = Json.object().put("status", value.asText());
            }
            List<Failure> found = new ArrayList<>();
            matchObject(path, value, (ObjectNode) Json.toNode(order), found, "");
            for (Failure failure : found) failures.add(new Failure(failure.path(), failure.message(), Set.of(order)));
        }
    }

    /** "A1" or, when two participants used the same id, "B/A1". */
    static OrderView findOrder(Venue venue, String key) {
        int slash = key.indexOf('/');
        if (slash > 0) return venue.order(key.substring(0, slash), key.substring(slash + 1));
        OrderView match = null;
        for (String participant : venue.participantIds()) {
            OrderView order = venue.order(participant, key);
            if (order == null) continue;
            if (match != null) {
                throw new IllegalArgumentException("ambiguous: both " + match.participant() + " and " + participant
                    + " used this id; write " + participant + "/" + key);
            }
            match = order;
        }
        return match;
    }

    private static void checkBook(JsonNode expected, Venue venue, List<Failure> failures) {
        perSymbol(expected, venue, failures, "book", (symbol, value, path) -> {
            for (String sideName : List.of("bids", "asks")) {
                if (!value.has(sideName)) continue;
                Side side = sideName.equals("bids") ? Side.BUY : Side.SELL;
                List<BookLevel> levels = venue.depth(symbol, side);
                JsonNode wanted = value.get(sideName);
                String actualText = levelsText(levels);
                boolean same = wanted.size() == levels.size();
                for (int i = 0; same && i < wanted.size(); i++) {
                    JsonNode level = wanted.get(i);
                    same = level.isArray() && level.size() == 2
                        && decimal(level.get(0)).compareTo(levels.get(i).price()) == 0
                        && level.get(1).asLong() == levels.get(i).quantity();
                }
                if (!same) {
                    failures.add(new Failure(path + "." + sideName, "expected " + Json.write(wanted) + ", got " + actualText,
                        Set.of()));
                }
            }
        });
    }

    private static void checkPositions(JsonNode expected, Venue venue, List<Failure> failures) {
        for (Iterator<Map.Entry<String, JsonNode>> it = expected.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            Map<String, Long> held = venue.positions(entry.getKey());
            for (Iterator<Map.Entry<String, JsonNode>> symbols = entry.getValue().fields(); symbols.hasNext(); ) {
                Map.Entry<String, JsonNode> position = symbols.next();
                long actual = held.getOrDefault(position.getKey(), 0L);
                if (actual != position.getValue().asLong()) {
                    failures.add(new Failure("positions." + entry.getKey() + "." + position.getKey(),
                        "expected " + position.getValue().asLong() + ", got " + actual, Set.of()));
                }
            }
        }
    }

    private interface SymbolCheck {
        void check(String symbol, JsonNode value, String path);
    }

    private static void perSymbol(JsonNode expected, Venue venue, List<Failure> failures, String name, SymbolCheck check) {
        List<String> symbols = venue.symbols();
        boolean keyedBySymbol = expected.isObject() && expected.size() > 0;
        for (Iterator<String> names = expected.fieldNames(); keyedBySymbol && names.hasNext(); ) {
            if (!symbols.contains(names.next())) keyedBySymbol = false;
        }
        if (!keyedBySymbol) {
            if (symbols.size() != 1) {
                failures.add(new Failure(name, "key this by symbol, e.g. " + name + ": {" + symbols.get(0) + ": …}", Set.of()));
                return;
            }
            check.check(symbols.get(0), expected, name);
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = expected.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            check.check(entry.getKey(), entry.getValue(), name + "." + entry.getKey());
        }
    }

    // ------------------------------------------------------------------ matching

    private static void matchObject(String path, JsonNode expected, ObjectNode actual, List<Failure> failures, String missing) {
        if (expected.isNull() || (expected.isTextual() && expected.asText().equalsIgnoreCase("none"))) {
            if (actual != null) failures.add(new Failure(path, "expected none, got " + Json.write(actual), Set.of()));
            return;
        }
        if (actual == null) {
            failures.add(new Failure(path, missing, Set.of()));
            return;
        }
        if (!expected.isObject()) {
            failures.add(new Failure(path, "expected a mapping of fields", Set.of()));
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = expected.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            String field = resolve(entry.getKey(), actual);
            JsonNode actualValue = actual.get(field);
            if (!same(entry.getValue(), actualValue, ENUM_FIELDS.contains(field))) {
                String prefix = path.isEmpty() ? "" : path + ".";
                failures.add(new Failure(prefix + entry.getKey(), "expected " + show(entry.getValue()) + ", got "
                    + (actualValue == null || actualValue.isNull() ? "none" : show(actualValue)), Set.of()));
            }
        }
    }

    private static String resolve(String key, ObjectNode actual) {
        if (actual.has(key)) return key;
        String alias = ALIASES.get(key);
        if (alias != null && actual.has(alias)) return alias;
        if (key.equals("side") && actual.has("surplusSide")) return "surplusSide";
        if (key.equals("type") && actual.has("orderType")) return "orderType";
        if (key.equals("surplus") && actual.has("surplusQty")) return "surplusQty";
        if (key.equals("qty") && actual.has("volume")) return "volume";
        if (key.equals("volume") && actual.has("quantity")) return "quantity";
        return alias == null ? key : alias;
    }

    static boolean same(JsonNode expected, JsonNode actual, boolean enumField) {
        boolean actualAbsent = actual == null || actual.isNull() || actual.isMissingNode();
        if (expected.isNull() || (expected.isTextual() && expected.asText().equalsIgnoreCase("none"))) return actualAbsent;
        if (actualAbsent) return false;
        if (actual.isNumber() || expected.isNumber()) {
            try {
                return decimal(expected).compareTo(decimal(actual)) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (actual.isBoolean()) return actual.asBoolean() == expected.asBoolean() && expected.isBoolean();
        if (actual.isTextual()) {
            String text = expected.asText();
            if (actual.asText().equals(text)) return true;
            // Enum values may be written loosely ("partially filled" for PARTIALLY_FILLED); ids and names may not.
            return enumField && actual.asText().equalsIgnoreCase(text.trim().replace(' ', '_').replace('-', '_'));
        }
        if (actual.isArray() && expected.isArray()) {
            if (actual.size() != expected.size()) return false;
            for (int i = 0; i < actual.size(); i++) if (!same(expected.get(i), actual.get(i), enumField)) return false;
            return true;
        }
        if (actual.isObject() && expected.isObject()) {
            // Like an event: only the fields written are checked (a quote acknowledgement's entries).
            for (Iterator<Map.Entry<String, JsonNode>> fields = expected.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!same(field.getValue(), actual.get(field.getKey()), ENUM_FIELDS.contains(field.getKey()))) return false;
            }
            return true;
        }
        return expected.equals(actual);
    }

    private static BigDecimal decimal(JsonNode node) {
        return node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText().trim());
    }

    private static String show(JsonNode node) {
        return node.isTextual() ? node.asText() : Json.write(node);
    }

    private static <T extends Event> List<ObjectNode> ofType(List<Event> events, Class<T> type) {
        List<ObjectNode> out = new ArrayList<>();
        for (Event event : events) if (type.isInstance(event)) out.add(Json.event(event));
        return out;
    }

    private static String summarise(List<ObjectNode> events) {
        Set<String> parts = new LinkedHashSet<>();
        for (ObjectNode event : events) {
            if (event.has("price") && event.has("quantity") && event.get("type").asText().equals("Trade")) {
                parts.add(event.get("quantity").asText() + " @ " + event.get("price").asText());
            } else if (event.has("code")) {
                parts.add(event.path("clOrdId").asText() + " " + event.get("code").asText());
            } else {
                parts.add(event.get("type").asText());
            }
        }
        return String.join(", ", parts);
    }

    private static String levelsText(List<BookLevel> levels) {
        StringBuilder text = new StringBuilder("[");
        for (BookLevel level : levels) {
            if (text.length() > 1) text.append(", ");
            text.append('[').append(level.price().toPlainString()).append(", ").append(level.quantity()).append(']');
        }
        return text.append(']').toString();
    }
}
