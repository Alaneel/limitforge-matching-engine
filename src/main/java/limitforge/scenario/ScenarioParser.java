package limitforge.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import limitforge.core.AuctionCutoffs;
import limitforge.core.Instrument;
import limitforge.core.NewOrder;
import limitforge.core.OrderType;
import limitforge.core.Participant;
import limitforge.core.Schedule;
import limitforge.core.Side;
import limitforge.core.StpMode;
import limitforge.core.TimeInForce;
import limitforge.core.VenueConfig;

/** Reads scenario files (YAML or JSON). Errors name the step and field that is wrong. */
public final class ScenarioParser {
    private static final Set<String> ACTIONS = Set.of(
        "buy", "sell", "cancel", "amend", "halt", "resume", "restrictShortSales", "marketWideHalt", "bust", "correct", "nextDay", "failNext", "cancelAll", "quote", "cancelQuotes", "block", "unblock", "expect");

    private ScenarioParser() {
    }

    public static Scenario parse(Path file) {
        try {
            return parse(Files.readString(file), file);
        } catch (IOException e) {
            throw new ScenarioException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    public static Scenario parse(String text, Path source) {
        JsonNode root;
        try {
            root = Json.YAML.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ScenarioException(where(source) + "not valid YAML: " + e.getOriginalMessage(), e);
        } catch (IOException e) {
            throw new ScenarioException(where(source) + "cannot read: " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) throw new ScenarioException(where(source) + "expected a mapping at the top level");
        checkKeys(root, "scenario", Set.of("name", "description", "venue", "instruments", "participants", "flows", "replays", "steps"));
        try {
            String name = root.path("name").asText(source == null ? "scenario" : source.getFileName().toString());
            String description = root.path("description").asText(null);
            VenueConfig config = config(root, source);
            List<Step> steps = parseSteps(root.path("steps"), config, new java.util.HashMap<>());
            return new Scenario(name, description, config, steps, source);
        } catch (ScenarioException e) {
            throw e;
        } catch (RuntimeException e) {
            // A shape the parser did not anticipate is still the file's fault, not a crash.
            throw new ScenarioException(where(source) + "invalid scenario: " + e, e);
        }
    }

    /** Parses only the venue part (venue, instruments, participants), e.g. for {@code limitforge serve}. */
    public static VenueConfig parseVenue(Path file) {
        try {
            JsonNode root = Json.YAML.readTree(Files.readString(file));
            if (root == null || !root.isObject()) throw new ScenarioException(where(file) + "expected a mapping");
            checkKeys(root, "venue file", Set.of("name", "description", "venue", "instruments", "participants", "flows", "replays", "steps"));
            return config(root, file);
        } catch (IOException e) {
            throw new ScenarioException("Cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    /** venue.date (the first trading day) and venue.holidays; weekends never trade. */
    private static limitforge.core.TradingCalendar calendar(JsonNode venue) {
        java.time.LocalDate first = venue.hasNonNull("date") ? date(venue.get("date"), "venue.date") : null;
        Set<java.time.LocalDate> holidays = new java.util.HashSet<>();
        JsonNode list = venue.path("holidays");
        if (!list.isMissingNode() && !list.isNull()) {
            if (!list.isArray()) throw new ScenarioException("venue.holidays: expected a list of dates like \"2027-01-18\"");
            for (int i = 0; i < list.size(); i++) holidays.add(date(list.get(i), "venue.holidays[" + i + "]"));
        }
        if (first != null && !new limitforge.core.TradingCalendar(null, holidays).isTradingDate(first)) {
            throw new ScenarioException("venue.date: " + first + " is a " + (holidays.contains(first) ? "holiday" : first.getDayOfWeek()
                .toString().toLowerCase()) + ", not a trading day");
        }
        java.util.Map<java.time.LocalDate, java.time.LocalTime> earlyCloses = new java.util.TreeMap<>();
        JsonNode early = venue.path("earlyCloses");
        if (!early.isMissingNode() && !early.isNull()) {
            if (!early.isObject()) throw new ScenarioException("venue.earlyCloses: expected dates with closing times, like {\"2027-12-24\": \"13:00\"}");
            for (Iterator<String> dates = early.fieldNames(); dates.hasNext(); ) {
                String text = dates.next();
                String path = "venue.earlyCloses." + text;
                java.time.LocalDate date = date(com.fasterxml.jackson.databind.node.TextNode.valueOf(text), path);
                java.time.LocalTime close = time(early.get(text), path, null);
                if (close == null) throw new ScenarioException(path + ": expected a closing time like \"13:00\"");
                earlyCloses.put(date, close);
            }
            if (first == null && !earlyCloses.isEmpty()) {
                throw new ScenarioException("venue.earlyCloses: needs venue.date, the first trading day, to know which day each is");
            }
        }
        try {
            return new limitforge.core.TradingCalendar(first, holidays, earlyCloses);
        } catch (IllegalArgumentException e) {
            throw new ScenarioException("venue.earlyCloses: " + e.getMessage());
        }
    }

    /**
     * venue.cutoffs: how long before the opening and closing auctions auction-only orders can no
     * longer be entered, cancelled or replaced, as {marketOnClose: 5m, ...}; or a listing market's
     * rules by name: NYSE, NASDAQ or CBOE.
     */
    static AuctionCutoffs cutoffs(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return AuctionCutoffs.NONE;
        java.time.Duration m2 = java.time.Duration.ofMinutes(2);
        java.time.Duration m5 = java.time.Duration.ofMinutes(5);
        java.time.Duration m10 = java.time.Duration.ofMinutes(10);
        if (node.isTextual()) {
            return switch (node.asText().trim().toUpperCase(java.util.Locale.ROOT)) {
                // NYSE Rule 7.35B(f): MOC and LOC orders rejected, and cancels too, from 10 minutes before
                // the close; Rule 7.35A: no restrictions before the Core Open Auction.
                case "NYSE" -> new AuctionCutoffs(null, null, null, m10, m10, m10);
                // Nasdaq Rule 4702(b): MOO/LOO until 9:28, cancels until 9:25; MOC until 3:55, LOC until
                // 3:58, cancels until 3:50.
                case "NASDAQ" -> new AuctionCutoffs(m2, m2, m5, m5, m2, m10);
                // Cboe BZX Rule 11.23: MOO/LOO until 9:28 and no cancels after; MOC until 3:55, LOC until
                // 3:59, cancels until 3:55.
                case "CBOE" -> new AuctionCutoffs(m2, m2, m2, m5, java.time.Duration.ofMinutes(1), m5);
                default -> throw new ScenarioException("venue.cutoffs: '" + node.asText()
                    + "' is not NYSE, NASDAQ or CBOE; or give the times, e.g. {marketOnClose: 10m, limitOnClose: 10m, cancelOnClose: 10m}");
            };
        }
        if (!node.isObject()) throw new ScenarioException("venue.cutoffs: expected NYSE, NASDAQ, CBOE or a mapping such as {marketOnClose: 10m}");
        checkKeys(node, "venue.cutoffs", Set.of("marketOnOpen", "limitOnOpen", "cancelOnOpen", "marketOnClose", "limitOnClose",
            "cancelOnClose"));
        try {
            return new AuctionCutoffs(duration(node.path("marketOnOpen"), "venue.cutoffs.marketOnOpen"),
                duration(node.path("limitOnOpen"), "venue.cutoffs.limitOnOpen"),
                duration(node.path("cancelOnOpen"), "venue.cutoffs.cancelOnOpen"),
                duration(node.path("marketOnClose"), "venue.cutoffs.marketOnClose"),
                duration(node.path("limitOnClose"), "venue.cutoffs.limitOnClose"),
                duration(node.path("cancelOnClose"), "venue.cutoffs.cancelOnClose"));
        } catch (IllegalArgumentException e) {
            throw new ScenarioException("venue.cutoffs: " + e.getMessage(), e);
        }
    }

    /**
     * venue.priceProtection: a listing market's market order collar and limit order price
     * protection by name (NASDAQ, NYSE or CBOE), or {marketCollar: {percent: 5, minimum: "0.25"},
     * limitProtection: {percent: 10, minimum: "0.50"}}.
     */
    static limitforge.core.PriceProtection priceProtection(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return limitforge.core.PriceProtection.NONE;
        if (node.isTextual()) {
            return switch (node.asText().trim().toUpperCase(java.util.Locale.ROOT)) {
                case "NASDAQ" -> limitforge.core.PriceProtection.NASDAQ;
                case "NYSE" -> limitforge.core.PriceProtection.NYSE;
                case "CBOE" -> limitforge.core.PriceProtection.CBOE;
                default -> throw new ScenarioException("venue.priceProtection: '" + node.asText()
                    + "' is not NASDAQ, NYSE or CBOE; or give the bands, e.g. {marketCollar: {percent: 5, minimum: \"0.25\"}}");
            };
        }
        if (!node.isObject()) {
            throw new ScenarioException("venue.priceProtection: expected NASDAQ, NYSE, CBOE or a mapping such as {marketCollar: {percent: 5}}");
        }
        checkKeys(node, "venue.priceProtection", Set.of("marketCollar", "limitProtection"));
        if (node.path("marketCollar").isObject()) {
            checkKeys(node.path("marketCollar"), "venue.priceProtection.marketCollar", Set.of("percent", "minimum", "tiered"));
        }
        return new limitforge.core.PriceProtection(band(node.path("marketCollar"), "venue.priceProtection.marketCollar"),
            band(node.path("limitProtection"), "venue.priceProtection.limitProtection"));
    }

    private static limitforge.core.PriceProtection.Band band(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {percent: 5, minimum: \"0.25\"}");
        checkKeys(node, path, Set.of("percent", "minimum", "tiered", "atThreshold", "lastSaleFallback", "regularHoursOnly"));
        try {
            return new limitforge.core.PriceProtection.Band(decimal(node.path("percent"), path + ".percent"),
                decimal(node.path("minimum"), path + ".minimum"), node.path("tiered").asBoolean(false),
                node.path("atThreshold").asBoolean(false), node.path("lastSaleFallback").asBoolean(false),
                node.path("regularHoursOnly").asBoolean(false));
        } catch (IllegalArgumentException e) {
            throw new ScenarioException(path + ": " + e.getMessage(), e);
        }
    }

    /** venue.circuitBreaker: {index: SYMBOL}, the instrument standing in for the S&P 500. */
    private static String circuitBreakerIndex(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isObject()) throw new ScenarioException("venue.circuitBreaker: expected a mapping such as {index: SPX}");
        checkKeys(node, "venue.circuitBreaker", Set.of("index"));
        return required(node, "index", "venue.circuitBreaker").asText();
    }

    private static java.time.LocalDate date(JsonNode node, String path) {
        try {
            return java.time.LocalDate.parse(node.asText().trim());
        } catch (DateTimeParseException e) {
            throw new ScenarioException(path + ": '" + node.asText() + "' is not a date like \"2027-01-04\"");
        }
    }

    private static VenueConfig config(JsonNode root, Path source) {
        JsonNode venue = root.path("venue");
        if (!venue.isMissingNode()) {
            checkKeys(venue, "venue", Set.of("start", "open", "closingCall", "close", "stp", "autoRegister", "date",
                "holidays", "earlyCloses", "circuitBreaker", "preMarket", "postMarket", "cutoffs",
                "priceProtection"));
        }
        Schedule defaults = Schedule.DEFAULT;
        Schedule schedule;
        try {
            schedule = new Schedule(
                time(venue.path("open"), "venue.open", defaults.open()),
                time(venue.path("closingCall"), "venue.closingCall", defaults.closingCall()),
                time(venue.path("close"), "venue.close", defaults.close()),
                time(venue.path("preMarket"), "venue.preMarket", null),
                time(venue.path("postMarket"), "venue.postMarket", null));
        } catch (IllegalArgumentException e) {
            throw new ScenarioException("venue: " + e.getMessage(), e);
        }
        VenueConfig.Builder builder = VenueConfig.builder()
            .schedule(schedule)
            .startTime(time(venue.path("start"), "venue.start", LocalTime.of(8, 0)))
            .stpMode(stp(venue.path("stp"), "venue.stp", StpMode.NONE))
            .autoRegister(venue.path("autoRegister").asBoolean(true))
            .calendar(calendar(venue))
            .circuitBreakerIndex(circuitBreakerIndex(venue.path("circuitBreaker")))
            .auctionCutoffs(cutoffs(venue.path("cutoffs")))
            .priceProtection(priceProtection(venue.path("priceProtection")));

        JsonNode instruments = root.path("instruments");
        if (!instruments.isArray() || instruments.isEmpty()) {
            throw new ScenarioException("instruments: list at least one instrument, e.g. - {symbol: ABC, tick: 0.01, lot: 100}");
        }
        for (int i = 0; i < instruments.size(); i++) {
            JsonNode node = instruments.get(i);
            String path = "instruments[" + i + "]";
            if (node.isTextual()) {
                builder.instrument(new Instrument(node.asText(), null, 1, null, null, null));
                continue;
            }
            checkKeys(node, path, Set.of("symbol", "tick", "ticks", "lot", "currency", "reference", "collarPercent",
                "dynamicRangePercent", "staticRangePercent", "interruption", "luld", "roundLot"));
            try {
                BigDecimal reference = decimal(node.path("reference"), path + ".reference");
                builder.instrument(new Instrument(
                    required(node, "symbol", path).asText(),
                    decimal(node.path("tick"), path + ".tick"),
                    node.path("lot").asLong(1),
                    node.path("currency").asText(null),
                    reference,
                    decimal(node.path("collarPercent"), path + ".collarPercent"),
                    decimal(node.path("dynamicRangePercent"), path + ".dynamicRangePercent"),
                    decimal(node.path("staticRangePercent"), path + ".staticRangePercent"),
                    duration(node.path("interruption"), path + ".interruption"),
                    tickTable(node.path("ticks"), path + ".ticks"),
                    luldTier(node.path("luld"), path + ".luld"),
                    roundLot(node.path("roundLot"), path + ".roundLot", reference)));
            } catch (IllegalArgumentException e) {
                throw new ScenarioException(path + ": " + e.getMessage(), e);
            }
        }

        JsonNode participants = root.path("participants");
        if (!participants.isMissingNode() && !participants.isNull() && !participants.isArray()) {
            throw new ScenarioException("participants: expected a list, e.g. - {id: ALGO, maxOrderQty: 1000}");
        }
        for (int i = 0; i < participants.size(); i++) {
            JsonNode node = participants.get(i);
            String path = "participants[" + i + "]";
            if (node.isTextual()) {
                builder.participant(Participant.of(node.asText()));
                continue;
            }
            checkKeys(node, path, Set.of("id", "stpGroup", "stp", "positionCheck", "currencies", "maxOrderQty", "maxMessagesPerSecond", "positions",
                "risk", "quoteProtection"));
            Set<String> currencies = new LinkedHashSet<>();
            node.path("currencies").forEach(c -> currencies.add(c.asText()));
            Map<String, Long> positions = new TreeMap<>();
            node.path("positions").fields().forEachRemaining(e -> positions.put(e.getKey(), e.getValue().asLong()));
            builder.participant(new Participant(
                required(node, "id", path).asText(),
                node.path("stpGroup").asText(null),
                stp(node.path("stp"), path + ".stp", null),
                node.path("positionCheck").asBoolean(false),
                currencies,
                node.path("maxOrderQty").asLong(0),
                positions,
                node.path("maxMessagesPerSecond").asInt(0),
                risk(node.path("risk"), path + ".risk"),
                quoteProtection(node.path("quoteProtection"), path + ".quoteProtection")));
        }
        JsonNode flows = root.path("flows");
        if (!flows.isMissingNode() && !flows.isNull() && !flows.isArray()) {
            throw new ScenarioException("flows: expected a list, e.g. - {symbol: XYZ, seed: 1}");
        }
        for (int i = 0; i < flows.size(); i++) {
            JsonNode node = flows.get(i);
            String path = "flows[" + i + "]";
            checkKeys(node, path, Set.of("symbol", "every", "seed", "mid", "levels", "spread", "volatility", "lots",
                "takers", "maker", "taker"));
            JsonNode lots = node.path("lots");
            long minLots = lots.isArray() ? lots.path(0).asLong(1) : lots.asLong(1);
            long maxLots = lots.isArray() ? lots.path(1).asLong(minLots) : lots.isMissingNode() ? 10 : minLots;
            try {
                builder.flow(new limitforge.core.Flow(
                    required(node, "symbol", path).asText(),
                    duration(node.path("every"), path + ".every"),
                    node.path("seed").asLong(1),
                    decimal(node.path("mid"), path + ".mid"),
                    node.path("levels").asInt(3),
                    node.path("spread").asInt(2),
                    node.path("volatility").asInt(1),
                    (int) minLots,
                    (int) maxLots,
                    node.path("takers").asDouble(0.3),
                    node.path("maker").asText(null),
                    node.path("taker").asText(null)));
            } catch (IllegalArgumentException e) {
                throw new ScenarioException(path + ": " + e.getMessage(), e);
            }
        }
        JsonNode replays = root.path("replays");
        if (!replays.isMissingNode() && !replays.isNull() && !replays.isArray()) {
            throw new ScenarioException("replays: expected a list, e.g. - {symbol: AAPL, file: AAPL_message.csv}");
        }
        for (int i = 0; i < replays.size(); i++) builder.replay(replay(replays.get(i), "replays[" + i + "]", source));
        try {
            return builder.build();
        } catch (IllegalArgumentException e) {
            throw new ScenarioException(e.getMessage(), e);
        }
    }

    /**
     * {@code {symbol: AAPL, file: AAPL_message_10.csv}} (a LOBSTER message file, relative to the
     * scenario) or {@code messages: |} with the lines inline; optional {@code maker}, {@code taker},
     * {@code day}, {@code offset} and {@code executions: trade | remove}.
     */
    private static limitforge.core.Replay replay(JsonNode node, String path, Path source) {
        if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {symbol: AAPL, file: AAPL_message.csv}");
        checkKeys(node, path, Set.of("symbol", "file", "messages", "maker", "taker", "day", "offset", "executions"));
        if (node.has("file") == node.has("messages")) throw new ScenarioException(path + ": give either 'file' or 'messages'");
        java.time.Duration offset = node.has("offset") ? duration(node.get("offset"), path + ".offset") : java.time.Duration.ZERO;
        String text;
        String file = null;
        if (node.has("file")) {
            Path resolved = Path.of(node.get("file").asText());
            if (!resolved.isAbsolute() && source != null && source.toAbsolutePath().getParent() != null) {
                resolved = source.toAbsolutePath().getParent().resolve(resolved);
            }
            file = resolved.toAbsolutePath().normalize().toString();
            try {
                text = Files.readString(resolved);
            } catch (IOException e) {
                throw new ScenarioException(path + ".file: cannot read " + resolved + ": " + e.getMessage(), e);
            }
        } else {
            JsonNode lines = node.get("messages");
            if (!lines.isTextual()) {
                throw new ScenarioException(path + ".messages: expected the LOBSTER lines as text (a YAML block starting with |)");
            }
            text = lines.asText();
        }
        JsonNode day = node.path("day");
        if (!day.isMissingNode() && !(day.isIntegralNumber() && day.canConvertToInt())) {
            throw new ScenarioException(path + ".day: expected a trading day number such as 1");
        }
        JsonNode executions = node.path("executions");
        try {
            return new limitforge.core.Replay(required(node, "symbol", path).asText(), node.path("maker").asText(null),
                node.path("taker").asText(null), day.asInt(1),
                executions.isMissingNode() ? null : parseEnum(limitforge.core.Replay.Executions.class, executions.asText(), path + ".executions"),
                file, offset, limitforge.core.Replay.lobster(text, offset));
        } catch (IllegalArgumentException e) {
            throw new ScenarioException(path + (file == null ? ".messages" : " (" + file + ")") + ": " + e.getMessage(), e);
        }
    }

    /**
     * Parses a list of steps (the {@code steps:} section, or a body posted to a live server).
     *
     * @param amendments counts amendments per order to generate default ids; keep one map per session
     */
    public static List<Step> parseSteps(JsonNode steps, VenueConfig config, Map<String, Integer> amendments) {
        if (steps.isMissingNode()) return List.of();
        if (!steps.isArray()) throw new ScenarioException("steps: expected a list");
        List<Step> out = new ArrayList<>();
        String onlySymbol = config.instruments().size() == 1 ? config.instruments().get(0).symbol() : null;
        for (int i = 0; i < steps.size(); i++) {
            int number = i + 1;
            JsonNode node = steps.get(i);
            String path = "step " + number;
            if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {at: \"09:30:00\"}");
            LocalTime at = time(node.path("at"), path + ".at", null);
            String action = null;
            for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
                String key = names.next();
                if (key.equals("at")) continue;
                if (!ACTIONS.contains(key)) {
                    throw new ScenarioException(path + ": unknown key '" + key + "'; expected at, " + String.join(", ", new java.util.TreeSet<>(ACTIONS)));
                }
                if (action != null) throw new ScenarioException(path + ": one action per step ('" + action + "' and '" + key + "')");
                action = key;
            }
            if (action == null && at == null) throw new ScenarioException(path + ": empty step");
            Command command = action == null ? null : command(action, node.get(action), path + "." + action, onlySymbol, amendments);
            out.add(new Step(number, at, command));
        }
        return out;
    }

    private static Command command(String action, JsonNode node, String path, String onlySymbol,
                                   Map<String, Integer> amendments) {
        switch (action) {
            case "buy", "sell" -> {
                checkKeys(node, path, Set.of("id", "by", "symbol", "qty", "price", "tif", "type", "stp", "display", "expire",
                    "expireDay", "stop", "minQty", "postOnly", "short", "hidden", "extendedHours"));
                BigDecimal price = decimal(node.path("price"), path + ".price");
                BigDecimal stop = decimal(node.path("stop"), path + ".stop");
                String typeText = node.path("type").asText(null);
                // Without 'type': a stop price makes a stop (no price) or stop limit order.
                OrderType type = typeText != null ? parseEnum(OrderType.class, typeText, path + ".type")
                    : stop != null ? (price == null ? OrderType.STOP : OrderType.STOP_LIMIT)
                    : price == null ? OrderType.MARKET : OrderType.LIMIT;
                String symbol = node.path("symbol").asText(onlySymbol);
                if (symbol == null) throw new ScenarioException(path + ": symbol is required when there are several instruments");
                return new Command.Submit(new NewOrder(
                    required(node, "by", path).asText(),
                    required(node, "id", path).asText(),
                    symbol,
                    action.equals("buy") ? Side.BUY : Side.SELL,
                    type,
                    tif(node.path("tif"), path + ".tif"),
                    quantity(required(node, "qty", path), path + ".qty"),
                    price,
                    stp(node.path("stp"), path + ".stp", null),
                    node.has("display") ? quantity(node.get("display"), path + ".display") : 0,
                    node.hasNonNull("expire") ? time(node.get("expire"), path + ".expire", null) : null,
                    stop,
                    node.hasNonNull("expireDay") ? day(node.get("expireDay"), path + ".expireDay") : null,
                    node.has("minQty") ? quantity(node.get("minQty"), path + ".minQty") : 0,
                    flag(node.path("postOnly"), path + ".postOnly"),
                    shortSale(node.path("short"), path + ".short"),
                    flag(node.path("hidden"), path + ".hidden"),
                    flag(node.path("extendedHours"), path + ".extendedHours")));
            }
            case "cancel" -> {
                checkKeys(node, path, Set.of("id", "by", "as"));
                return new Command.Cancel(required(node, "by", path).asText(), required(node, "id", path).asText(),
                    node.path("as").asText(null));
            }
            case "amend" -> {
                checkKeys(node, path, Set.of("id", "by", "as", "qty", "price", "stop"));
                JsonNode qty = node.path("qty");
                BigDecimal price = decimal(node.path("price"), path + ".price");
                BigDecimal stop = decimal(node.path("stop"), path + ".stop");
                if (qty.isMissingNode() && price == null && stop == null) {
                    throw new ScenarioException(path + ": give qty, price, stop or a combination");
                }
                String id = required(node, "id", path).asText();
                String by = required(node, "by", path).asText();
                // Without 'as', the new client order id is <id>#2, <id>#3, … (the order stays addressable by any of its ids).
                int version = amendments.merge(by + "\u0000" + id, 1, Integer::sum) + 1;
                return new Command.Amend(by, id, node.path("as").asText(id + "#" + version),
                    qty.isMissingNode() ? null : quantity(qty, path + ".qty"), price, stop);
            }
            case "halt" -> {
                return new Command.Halt(symbolOf(node, path, onlySymbol));
            }
            case "resume" -> {
                return new Command.Resume(symbolOf(node, path, onlySymbol));
            }
            case "restrictShortSales" -> {
                return new Command.RestrictShortSales(symbolOf(node, path, onlySymbol));
            }
            case "marketWideHalt" -> {
                // marketWideHalt: 1, or marketWideHalt: {level: 1}
                JsonNode level = node;
                if (node != null && node.isObject()) {
                    checkKeys(node, path, Set.of("level"));
                    level = required(node, "level", path);
                }
                if (level == null || !level.canConvertToInt() || !level.isIntegralNumber() || level.asInt() < 1 || level.asInt() > 3) {
                    throw new ScenarioException(path + ": expected the circuit breaker level 1, 2 or 3, e.g. marketWideHalt: 1");
                }
                return new Command.MarketWideHalt(level.asInt());
            }
            case "nextDay" -> {
                // nextDay: true (or {} / null); 'at' on the same step moves the clock first, on the current day.
                if (!(node == null || node.isNull() || (node.isBoolean() && node.asBoolean()) || (node.isObject() && node.isEmpty()))) {
                    throw new ScenarioException(path + ": write nextDay: true");
                }
                return new Command.NextDay();
            }
            case "bust" -> {
                // bust: 3, or bust: {trade: 3}; the trade id is shown on each TRADE line ("trade 3").
                JsonNode trade = node;
                if (node.isObject()) {
                    checkKeys(node, path, Set.of("trade"));
                    trade = required(node, "trade", path);
                }
                if (!trade.canConvertToLong() || !trade.isIntegralNumber() || trade.asLong() < 1) {
                    throw new ScenarioException(path + ": expected a trade id such as 3, got " + trade);
                }
                return new Command.Bust(trade.asLong());
            }
            case "correct" -> {
                // correct: {trade: 3, price: "100.05"}
                checkKeys(node, path, Set.of("trade", "price"));
                JsonNode trade = required(node, "trade", path);
                if (!trade.canConvertToLong() || !trade.isIntegralNumber() || trade.asLong() < 1) {
                    throw new ScenarioException(path + ".trade: expected a trade id such as 3, got " + trade);
                }
                return new Command.Correct(trade.asLong(), decimal(required(node, "price", path), path + ".price"));
            }
            case "failNext" -> {
                checkKeys(node, path, Set.of("by", "count", "text"));
                return new Command.FailNext(required(node, "by", path).asText(), node.path("count").asInt(1),
                    node.path("text").asText(null));
            }
            case "cancelAll" -> {
                if (node.isTextual()) return new Command.CancelAll(node.asText(), null);
                checkKeys(node, path, Set.of("by", "reason", "symbol", "side"));
                JsonNode reason = node.path("reason");
                JsonNode side = node.path("side");
                return new Command.CancelAll(required(node, "by", path).asText(), reason.isMissingNode() ? null
                    : parseEnum(limitforge.core.CancelReason.class, reason.asText(), path + ".reason"),
                    node.hasNonNull("symbol") ? node.get("symbol").asText() : null,
                    side.isMissingNode() ? null : parseEnum(limitforge.core.Side.class, side.asText(), path + ".side"));
            }
            case "quote" -> {
                // quote: {by: MM, id: Q1, entries: [{symbol: DEMO, id: E1, bid: "99.90", bidSize: 100, offer: ..., offerSize: ...}]}
                // or one entry inline: {by: MM, symbol: DEMO, bid: ..., bidSize: ..., offer: ..., offerSize: ...}
                // reset: true first lifts tripped market maker protection; with nothing else, it only does that.
                if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {by: MM, entries: [...]}");
                String by = required(node, "by", path).asText();
                JsonNode resetNode = node.path("reset");
                if (!resetNode.isMissingNode() && !resetNode.isBoolean()) throw new ScenarioException(path + ".reset: expected true or false");
                boolean reset = resetNode.asBoolean(false);
                List<limitforge.core.QuoteEntry> entries = new ArrayList<>();
                if (node.has("entries")) {
                    checkKeys(node, path, Set.of("by", "id", "entries", "reset"));
                    JsonNode list = node.get("entries");
                    if (!list.isArray() || list.isEmpty() && !reset) throw new ScenarioException(path + ".entries: expected a list of entries");
                    for (int i = 0; i < list.size(); i++) {
                        String at = path + ".entries[" + i + "]";
                        checkKeys(list.get(i), at, Set.of("symbol", "id", "bid", "bidSize", "offer", "offerSize"));
                        entries.add(quoteEntry(list.get(i), at, onlySymbol, list.get(i).path("id")));
                    }
                } else {
                    checkKeys(node, path, Set.of("by", "id", "entry", "symbol", "bid", "bidSize", "offer", "offerSize", "reset"));
                    boolean onlyReset = reset && !node.has("entry") && !node.has("symbol") && !node.has("bid") && !node.has("bidSize")
                        && !node.has("offer") && !node.has("offerSize");
                    if (!onlyReset) entries.add(quoteEntry(node, path, onlySymbol, node.path("entry")));
                }
                // Without 'id', quotes are numbered Q1, Q2, … per participant.
                int number = amendments.merge("\u0001quote\u0000" + by, 1, Integer::sum);
                return new Command.Quote(by, node.path("id").asText("Q" + number), entries, reset);
            }
            case "cancelQuotes" -> {
                // cancelQuotes: MM (all), or {by: MM, symbols: [DEMO]}
                if (node.isTextual()) return new Command.CancelQuotes(node.asText(), List.of(), null);
                checkKeys(node, path, Set.of("by", "symbols", "reason"));
                List<String> symbols = new ArrayList<>();
                JsonNode listed = node.path("symbols");
                if (listed.isTextual()) {
                    symbols.add(listed.asText());
                } else if (listed.isArray()) {
                    for (JsonNode symbol : listed) symbols.add(symbol.asText());
                } else if (!listed.isMissingNode()) {
                    throw new ScenarioException(path + ".symbols: expected a symbol or a list of symbols");
                }
                JsonNode reason = node.path("reason");
                return new Command.CancelQuotes(required(node, "by", path).asText(), symbols, reason.isMissingNode() ? null
                    : parseEnum(limitforge.core.CancelReason.class, reason.asText(), path + ".reason"));
            }
            case "block" -> {
                // block: ALGO (the kill switch, orders stay), or block: {by: ALGO, cancel: true}
                if (node.isTextual()) return new Command.Block(node.asText(), false);
                if (!node.isObject()) throw new ScenarioException(path + ": expected a participant, or {by: ALGO, cancel: true}");
                checkKeys(node, path, Set.of("by", "cancel"));
                return new Command.Block(required(node, "by", path).asText(), flag(node.path("cancel"), path + ".cancel"));
            }
            case "unblock" -> {
                if (node.isTextual()) return new Command.Unblock(node.asText());
                if (!node.isObject()) throw new ScenarioException(path + ": expected a participant, or {by: ALGO}");
                checkKeys(node, path, Set.of("by"));
                return new Command.Unblock(required(node, "by", path).asText());
            }
            case "expect" -> {
                if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping");
                checkKeys(node, path, Expectations.KEYS);
                return new Command.Expect(node);
            }
            default -> throw new IllegalStateException(action);
        }
    }

    /**
     * participants[].risk: {maxOrderNotional: "1000000", creditLimit: "5000000", cancelOnBreach: true,
     * maxDuplicates: 3, duplicateWindow: 1s, restrictedSymbols: [XYZ]}.
     */
    /** {@code quoteProtection: {window: 1s, volume: 500, fills: 10, percent: 200}}: any of the three limits. */
    static limitforge.core.QuoteProtection quoteProtection(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {window: 1s, volume: 500}");
        checkKeys(node, path, Set.of("window", "volume", "fills", "percent"));
        for (String limit : List.of("volume", "fills", "percent")) {
            JsonNode value = node.path(limit);
            boolean fits = limit.equals("volume") ? value.canConvertToLong() : value.canConvertToInt();
            if (!value.isMissingNode() && !(value.isIntegralNumber() && fits && value.asLong() >= 0)) {
                throw new ScenarioException(path + "." + limit + ": expected a whole number, 0 or more");
            }
        }
        try {
            return new limitforge.core.QuoteProtection(duration(required(node, "window", path), path + ".window"),
                node.path("volume").asLong(0), node.path("fills").asInt(0), node.path("percent").asInt(0));
        } catch (IllegalArgumentException e) {
            throw new ScenarioException(path + ": " + e.getMessage(), e);
        }
    }

    static limitforge.core.RiskLimits risk(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping such as {creditLimit: \"1000000\"}");
        checkKeys(node, path, Set.of("maxOrderNotional", "creditLimit", "cancelOnBreach", "maxDuplicates", "duplicateWindow",
            "restrictedSymbols"));
        JsonNode symbols = node.path("restrictedSymbols");
        if (!symbols.isMissingNode() && !symbols.isArray()) throw new ScenarioException(path + ".restrictedSymbols: expected a list");
        Set<String> restricted = new LinkedHashSet<>();
        symbols.forEach(symbol -> restricted.add(symbol.asText()));
        JsonNode duplicates = node.path("maxDuplicates");
        if (!duplicates.isMissingNode() && !(duplicates.isIntegralNumber() && duplicates.canConvertToInt())) {
            throw new ScenarioException(path + ".maxDuplicates: expected a whole number");
        }
        try {
            return new limitforge.core.RiskLimits(decimal(node.path("maxOrderNotional"), path + ".maxOrderNotional"),
                decimal(node.path("creditLimit"), path + ".creditLimit"), flag(node.path("cancelOnBreach"), path + ".cancelOnBreach"),
                duplicates.asInt(0), duration(node.path("duplicateWindow"), path + ".duplicateWindow"), restricted);
        } catch (IllegalArgumentException e) {
            throw new ScenarioException(path + ": " + e.getMessage(), e);
        }
    }

    private static String symbolOf(JsonNode node, String path, String onlySymbol) {
        if (node.isTextual()) return node.asText();
        if (node.isNull() || node.isMissingNode() || (node.isObject() && node.isEmpty())) {
            if (onlySymbol == null) throw new ScenarioException(path + ": name the symbol");
            return onlySymbol;
        }
        return required(node, "symbol", path).asText();
    }

    static TimeInForce tif(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return TimeInForce.DAY;
        String text = node.asText().trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (text) {
            case "OPG", "AT_OPEN", "MOO", "LOO" -> TimeInForce.AT_THE_OPEN;
            case "ATC", "AT_CLOSE", "MOC", "LOC" -> TimeInForce.AT_THE_CLOSE;
            default -> parseEnum(TimeInForce.class, text, path);
        };
    }

    private static StpMode stp(JsonNode node, String path, StpMode fallback) {
        if (node.isMissingNode() || node.isNull()) return fallback;
        return parseEnum(StpMode.class, node.asText(), path);
    }

    static <E extends Enum<E>> E parseEnum(Class<E> type, String text, String path) {
        String normalised = text.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        try {
            return Enum.valueOf(type, normalised);
        } catch (IllegalArgumentException e) {
            List<String> names = new ArrayList<>();
            for (E constant : type.getEnumConstants()) names.add(constant.name());
            throw new ScenarioException(path + ": '" + text + "' is not one of " + names, e);
        }
    }

    static LocalTime time(JsonNode node, String path, LocalTime fallback) {
        if (node.isMissingNode() || node.isNull()) return fallback;
        if (!node.isTextual()) {
            throw new ScenarioException(path + ": write times as quoted strings, e.g. \"09:30:00\" (got " + node + ")");
        }
        try {
            return LocalTime.parse(node.asText().trim());
        } catch (DateTimeParseException e) {
            throw new ScenarioException(path + ": '" + node.asText() + "' is not a time like \"09:30:00\"", e);
        }
    }

    /** "00:00:05", "5s", "500ms", "2m" or a number of seconds. */
    static java.time.Duration duration(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) return java.time.Duration.ofMillis(Math.round(node.asDouble() * 1000));
        String text = node.asText().trim();
        try {
            // Millisecond precision, as written back by ScenarioWriter, so a journal replays on the same grid.
            if (text.contains(":")) return java.time.Duration.ofMillis(LocalTime.parse(text).toNanoOfDay() / 1_000_000);
            if (text.endsWith("ms")) return java.time.Duration.ofMillis(Long.parseLong(text.substring(0, text.length() - 2)));
            if (text.endsWith("s")) return java.time.Duration.ofMillis(Math.round(Double.parseDouble(text.substring(0, text.length() - 1)) * 1000));
            if (text.endsWith("m")) return java.time.Duration.ofMinutes(Long.parseLong(text.substring(0, text.length() - 1)));
        } catch (NumberFormatException | DateTimeParseException e) {
            // fall through
        }
        throw new ScenarioException(path + ": '" + text + "' is not a duration like \"5s\", \"500ms\" or \"00:00:05\"");
    }

    /** A tick table: {"0": "0.0001", "1.00": "0.01"}, band start price to tick. */
    private static java.util.NavigableMap<BigDecimal, BigDecimal> tickTable(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isObject() || node.isEmpty()) {
            throw new ScenarioException(path + ": expected a map from band start price to tick, e.g. {\"0\": \"0.0001\", \"1.00\": \"0.01\"}");
        }
        java.util.TreeMap<BigDecimal, BigDecimal> table = new java.util.TreeMap<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            var band = fields.next();
            BigDecimal from;
            try {
                from = new BigDecimal(band.getKey().trim());
            } catch (NumberFormatException e) {
                throw new ScenarioException(path + ": '" + band.getKey() + "' is not a price", e);
            }
            BigDecimal tick = decimal(band.getValue(), path + "." + band.getKey());
            if (tick == null) throw new ScenarioException(path + "." + band.getKey() + ": a tick is needed");
            if (table.put(from, tick) != null) throw new ScenarioException(path + ": two bands start at " + from.toPlainString());
        }
        return table;
    }

    static BigDecimal decimal(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) return node.decimalValue();
            return new BigDecimal(node.asText().trim());
        } catch (NumberFormatException e) {
            throw new ScenarioException(path + ": '" + node.asText() + "' is not a number", e);
        }
    }

    /** short: true (sell short), exempt (sell short exempt) or false; absent means a long sale. */
    private static limitforge.core.ShortSale shortSale(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull() || (node.isBoolean() && !node.asBoolean())) return null;
        if (node.isBoolean()) return limitforge.core.ShortSale.SHORT;
        if (node.isTextual() && node.asText().equalsIgnoreCase("exempt")) return limitforge.core.ShortSale.SHORT_EXEMPT;
        throw new ScenarioException(path + ": expected true, false or exempt, got " + node);
    }

    /** An optional true/false; absent means false. */
    private static boolean flag(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return false;
        if (!node.isBoolean()) throw new ScenarioException(path + ": expected true or false, got " + node);
        return node.asBoolean();
    }

    /** One quote entry; its id defaults to the symbol. Sizes may be negative here: the venue rejects them. */
    private static limitforge.core.QuoteEntry quoteEntry(JsonNode node, String path, String onlySymbol, JsonNode id) {
        // An explicit null (a FIX entry without Symbol, as journaled) stays null: the venue rejects it.
        boolean noSymbol = node.has("symbol") && node.get("symbol").isNull();
        String symbol = node.hasNonNull("symbol") ? node.get("symbol").asText() : noSymbol ? null : onlySymbol;
        if (symbol == null && !noSymbol) throw new ScenarioException(path + ": 'symbol' is required");
        return new limitforge.core.QuoteEntry(symbol, id.isMissingNode() || id.isNull() ? symbol : id.asText(),
            decimal(node.path("bid"), path + ".bid"), signedQuantity(node.path("bidSize"), path + ".bidSize"),
            decimal(node.path("offer"), path + ".offer"), signedQuantity(node.path("offerSize"), path + ".offerSize"));
    }

    private static Long signedQuantity(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (node.isIntegralNumber()) return node.asLong();
        if (node.isTextual() && node.asText().matches("-?\\d+")) return Long.parseLong(node.asText());
        throw new ScenarioException(path + ": expected a whole number, got " + node);
    }

    private static long quantity(JsonNode node, String path) {
        if (node.isIntegralNumber()) return node.asLong();
        if (node.isTextual() && node.asText().matches("\\d+")) return Long.parseLong(node.asText());
        throw new ScenarioException(path + ": expected a whole number, got " + node);
    }

    /** roundLot: a number of shares, or US for the Reg NMS tier of the reference price; absent means the lot. */
    private static long roundLot(JsonNode node, String path, BigDecimal reference) {
        if (node.isMissingNode() || node.isNull()) return 0;
        if (node.isTextual() && node.asText().equals("US")) return Instrument.usRoundLot(reference);
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.asLong() <= 0) {
            throw new ScenarioException(path + ": expected a positive whole number of shares, or US, got " + node);
        }
        return node.asLong();
    }

    /** Limit Up-Limit Down tier: 1 or 2, or absent for none. */
    private static Integer luldTier(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) return null;
        if (!node.isInt() || node.asInt() != 1 && node.asInt() != 2) {
            throw new ScenarioException(path + ": expected the LULD tier, 1 or 2 (got " + node + ")");
        }
        return node.asInt();
    }

    private static int day(JsonNode node, String path) {
        if (node.canConvertToInt() && node.isIntegralNumber() && node.asInt() >= 1) return node.asInt();
        if (node.isTextual() && node.asText().matches("[1-9]\\d{0,8}")) return Integer.parseInt(node.asText());
        throw new ScenarioException(path + ": expected a trading day number (1 is the first day), got " + node);
    }

    private static JsonNode required(JsonNode node, String key, String path) {
        JsonNode value = node.path(key);
        if (value.isMissingNode() || value.isNull() || (value.isTextual() && value.asText().isBlank())) {
            throw new ScenarioException(path + ": '" + key + "' is required");
        }
        return value;
    }

    private static void checkKeys(JsonNode node, String path, Set<String> allowed) {
        if (!node.isObject()) throw new ScenarioException(path + ": expected a mapping");
        for (Iterator<String> names = node.fieldNames(); names.hasNext(); ) {
            String key = names.next();
            if (!allowed.contains(key)) {
                throw new ScenarioException(path + ": unknown key '" + key + "' (allowed: " + String.join(", ", new java.util.TreeSet<>(allowed)) + ")");
            }
        }
    }

    private static String where(Path source) {
        return source == null ? "" : source + ": ";
    }
}
