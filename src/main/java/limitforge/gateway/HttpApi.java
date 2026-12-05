package limitforge.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;
import limitforge.core.BookLevel;
import limitforge.core.Event;
import limitforge.core.OrderView;
import limitforge.core.Side;
import limitforge.core.Venue;
import limitforge.scenario.Explainer;
import limitforge.scenario.Json;
import limitforge.scenario.ScenarioException;
import limitforge.scenario.ScenarioRunner;

/**
 * HTTP control API. Commands use the scenario step syntax, so anything a scenario file can do a test
 * can do over HTTP, including {@code expect} blocks.
 */
final class HttpApi {
    private static final int MAX_BODY = 1 << 20;

    private final LiveVenue live;
    private final HttpServer server;

    private HttpApi(LiveVenue live, HttpServer server) {
        this.live = live;
        this.server = server;
    }

    static HttpApi start(LiveVenue live, ServerOptions options) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(options.bind, options.httpPort), 0);
            HttpApi api = new HttpApi(live, server);
            server.createContext("/", api::handle);
            server.setExecutor(Executors.newFixedThreadPool(4, r -> {
                Thread thread = new Thread(r, "limitforge-http");
                thread.setDaemon(true);
                return thread;
            }));
            server.start();
            return api;
        } catch (IOException e) {
            throw new IllegalStateException("cannot start HTTP API on port " + options.httpPort + ": " + e.getMessage(), e);
        }
    }

    int port() {
        return server.getAddress().getPort();
    }

    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            route(exchange);
        } catch (ScenarioException | IllegalArgumentException e) {
            json(exchange, 400, error(e.getMessage()));
        } catch (IllegalStateException e) {
            json(exchange, 409, error(e.getMessage()));
        } catch (RuntimeException e) {
            json(exchange, 500, error(e.toString()));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        URI uri = exchange.getRequestURI();
        String[] parts = uri.getPath().replaceAll("^/+|/+$", "").split("/");
        String head = parts[0];
        switch (method + " " + head) {
            case "GET " -> json(exchange, 200, index());
            case "GET health" -> json(exchange, 200, Json.object().put("status", "ok"));
            case "GET state" -> json(exchange, 200, live.query(HttpApi::state));
            case "POST steps" -> steps(exchange, body(exchange));
            case "POST clock" -> {
                JsonNode body = body(exchange);
                if (!body.hasNonNull("to")) throw new IllegalArgumentException("body must be {\"to\": \"HH:MM:SS\"}");
                if (live.realtime()) throw new IllegalStateException("the clock is realtime");
                steps(exchange, Json.object().put("at", body.get("to").asText()));
            }
            case "POST reset" -> {
                live.reset();
                json(exchange, 200, live.query(HttpApi::state));
            }
            case "POST faults" -> {
                JsonNode body = body(exchange);
                if (!body.hasNonNull("by")) throw new IllegalArgumentException("body must name a participant: {\"by\": …}");
                String by = body.get("by").asText();
                boolean disconnect = body.path("disconnect").asBoolean(false);
                if (body.path("gapNext").asLong() > FixGateway.MAX_GAP) {
                    throw new IllegalArgumentException("gapNext must be at most " + FixGateway.MAX_GAP);
                }
                if (disconnect && !live.fix().connected(by)) {
                    json(exchange, 409, error(by + " has no FIX session to disconnect"));
                    return;
                }
                if (body.has("ackDelayMs")) live.fix().setAckDelay(by, body.get("ackDelayMs").asLong());
                if (body.has("dropNext")) live.fix().dropNext(by, body.get("dropNext").asInt());
                if (body.has("duplicateNext")) live.fix().duplicateNext(by, body.get("duplicateNext").asInt());
                if (body.has("gapNext")) live.fix().gapNext(by, body.get("gapNext").asInt());
                if (body.has("pendingStates")) live.fix().pendingStates(by, body.get("pendingStates").asBoolean());
                if (disconnect) live.fix().disconnect(by);
                if (body.has("rejectNext")) {
                    ObjectNode fail = Json.object();
                    fail.putObject("failNext").put("by", body.get("by").asText()).put("count", body.get("rejectNext").asInt())
                        .put("text", body.path("text").asText("Rejected by fault injection"));
                    steps(exchange, fail);
                    return;
                }
                json(exchange, 200, Json.object().put("ok", true));
            }
            case "GET book" -> {
                if (parts.length < 2) throw new IllegalArgumentException("use /book/{symbol}");
                json(exchange, 200, live.query(venue -> book(venue, parts[1])));
            }
            case "GET orders" -> {
                if (parts.length < 3) throw new IllegalArgumentException("use /orders/{participant}/{clOrdId}");
                ObjectNode result = live.query(venue -> {
                    OrderView order = venue.order(parts[1], parts[2]);
                    if (order == null) return null;
                    ObjectNode node = (ObjectNode) Json.toNode(order);
                    ArrayNode why = node.putArray("explanation");
                    Explainer.explain(venue, order).forEach(why::add);
                    return node;
                });
                if (result == null) json(exchange, 404, error("no order " + parts[2] + " for " + parts[1]));
                else json(exchange, 200, result);
            }
            case "GET events" -> {
                long after = queryLong(uri, "after", 0);
                int limit = (int) queryLong(uri, "limit", 1000);
                ArrayNode events = live.query(venue -> {
                    ArrayNode out = Json.array();
                    for (Event event : venue.eventsAfter(after)) {
                        if (out.size() >= limit) break;
                        out.add(Json.event(event));
                    }
                    return out;
                });
                json(exchange, 200, events);
            }
            case "GET journal" -> text(exchange, 200, "application/yaml", live.journal());
            default -> json(exchange, 404, error("no route " + method + " " + uri.getPath() + "; GET / lists the routes"));
        }
    }

    private void steps(HttpExchange exchange, JsonNode body) throws IOException {
        JsonNode steps = body.isArray() ? body : body.has("steps") ? body.get("steps") : Json.array().add(body);
        LiveVenue.StepsResult result = live.applySteps(steps);
        ObjectNode response = Json.object();
        response.put("ok", result.ok());
        if (result.error() != null) response.put("error", result.error());
        ArrayNode failures = response.putArray("failures");
        for (ScenarioRunner.Failure failure : result.failures()) {
            ObjectNode node = failures.addObject();
            node.put("path", failure.path());
            node.put("message", failure.message());
            ArrayNode why = node.putArray("explanation");
            failure.explanation().forEach(why::add);
        }
        ArrayNode events = response.putArray("events");
        for (Event event : result.events()) events.add(Json.event(event));
        json(exchange, result.error() != null ? 409 : 200, response);
    }

    private static ObjectNode index() {
        ObjectNode node = Json.object();
        node.put("name", "LimitForge");
        node.put("version", limitforge.cli.Main.VERSION);
        ArrayNode routes = node.putArray("routes");
        for (String route : List.of(
            "POST /steps     one step, a list of steps, or {steps: [...]} in scenario syntax (buy, sell, cancel, amend, halt, resume, restrictShortSales, marketWideHalt, block, unblock, bust, correct, nextDay, failNext, cancelAll, expect, at)",
            "POST /clock     {to: \"HH:MM:SS\"} — advance virtual time (manual clock)",
            "POST /faults    {by, ackDelayMs?, rejectNext?, text?, dropNext?, duplicateNext?, gapNext?, pendingStates?, disconnect?} — delay FIX"
                + " messages, reject the next orders, lose or duplicate the next order responses, skip sequence numbers"
                + " before the next one, or drop the FIX connection",
            "POST /reset     discard orders, positions and the journal",
            "GET  /state     trading day, time, today's closing call and close, auction cutoffs, price protection, blocked participants, any market-wide halt, phases, reference prices",
            "GET  /book/{symbol}                    depth, and the round-lot quote",
            "GET  /orders/{participant}/{clOrdId}   order state and explanation",
            "GET  /events?after=N&limit=M",
            "GET  /journal   the session as a replayable scenario file")) {
            routes.add(route);
        }
        return node;
    }

    private static void putBand(ObjectNode parent, String key, limitforge.core.PriceProtection.Band band) {
        if (band == null) return;
        ObjectNode node = parent.putObject(key);
        if (band.percent() != null) node.put("percent", band.percent().toPlainString());
        else node.put("percent", "10/5/3 by price");
        node.put("minimum", band.minimum().toPlainString());
        node.put("atThreshold", band.atThreshold());
        node.put("lastSaleFallback", band.lastSaleFallback());
        node.put("regularHoursOnly", band.regularHoursOnly());
    }

    private static void putCutoff(ObjectNode node, String key, java.time.Duration before, java.time.LocalTime auction) {
        if (before != null) node.put(key, Json.time(limitforge.core.AuctionCutoffs.at(before, auction)));
    }

    private static ObjectNode state(Venue venue) {
        ObjectNode node = Json.object();
        node.put("day", venue.day());
        node.put("time", Json.time(venue.now()));
        // Today's closing call and close: earlier on an early close day.
        node.put("closingCall", Json.time(venue.schedule().closingCall()));
        node.put("close", Json.time(venue.schedule().close()));
        // Today's auction-only order cutoffs, if the venue has any (they move with an early close).
        limitforge.core.AuctionCutoffs c = venue.config().auctionCutoffs();
        if (c.any()) {
            ObjectNode cutoffs = node.putObject("cutoffs");
            java.time.LocalTime open = venue.schedule().open();
            java.time.LocalTime close = venue.schedule().close();
            putCutoff(cutoffs, "marketOnOpen", c.marketOnOpen(), open);
            putCutoff(cutoffs, "limitOnOpen", c.limitOnOpen(), open);
            putCutoff(cutoffs, "cancelOnOpen", c.cancelOnOpen(), open);
            putCutoff(cutoffs, "marketOnClose", c.marketOnClose(), close);
            putCutoff(cutoffs, "limitOnClose", c.limitOnClose(), close);
            putCutoff(cutoffs, "cancelOnClose", c.cancelOnClose(), close);
        }
        // Market order collars and limit order price protection, if the venue has any.
        limitforge.core.PriceProtection protection = venue.config().priceProtection();
        if (protection.any()) {
            ObjectNode bands = node.putObject("priceProtection");
            putBand(bands, "marketCollar", protection.marketCollar());
            putBand(bands, "limitProtection", protection.limitProtection());
        }
        // Participants whose order entry is blocked (credit limit breached, or the kill switch), with their exposure.
        ObjectNode blockedNode = null;
        for (String id : venue.participantIds()) {
            String reason = venue.blockedReason(id);
            if (reason == null) continue;
            if (blockedNode == null) blockedNode = node.putObject("blocked");
            ObjectNode entry = blockedNode.putObject(id);
            entry.put("reason", reason);
            entry.put("exposure", venue.exposure(id).toPlainString());
        }
        node.put("lastSeq", venue.lastSeq());
        // A market-wide circuit breaker halt in effect (a Level 3 halt ends with the close).
        if (venue.marketWideHalt() != 0 && venue.sessionPhase() != limitforge.core.Phase.CLOSED) {
            ObjectNode halt = node.putObject("marketWideHalt");
            halt.put("level", venue.marketWideHalt());
            halt.set("endsAt", Json.toNode(venue.marketWideHaltEnds()));
        }
        ObjectNode symbols = node.putObject("symbols");
        for (String symbol : venue.symbols()) {
            ObjectNode item = symbols.putObject(symbol);
            item.put("phase", venue.phase(symbol).name());
            item.set("referencePrice", Json.toNode(venue.referencePrice(symbol)));
            item.put("shortSaleRestricted", venue.shortSalesRestricted(symbol));
            limitforge.core.Event.PriceBand band = venue.priceBand(symbol);
            if (band != null) { // Limit Up-Limit Down bands in effect now
                ObjectNode bands = item.putObject("priceBand");
                bands.set("reference", Json.toNode(band.reference()));
                bands.set("lower", Json.toNode(band.lower()));
                bands.set("upper", Json.toNode(band.upper()));
                bands.put("limitState", venue.limitState(symbol).name());
            }
        }
        ArrayNode participants = node.putArray("participants");
        venue.participantIds().forEach(participants::add);
        return node;
    }

    private static ObjectNode book(Venue venue, String symbol) {
        ObjectNode node = Json.object();
        node.put("symbol", symbol);
        node.put("phase", venue.phase(symbol).name());
        node.put("time", Json.time(venue.now()));
        for (Side side : Side.values()) {
            ArrayNode levels = node.putArray(side == Side.BUY ? "bids" : "asks");
            for (BookLevel level : venue.depth(symbol, side)) {
                levels.addArray().add(level.price()).add(level.quantity()).add(level.orders());
            }
        }
        // The round-lot quote: with a round lot larger than the lot, odd lots in the levels may be better.
        Event.BookTop quote = venue.quote(symbol);
        ObjectNode quoted = node.putObject("quote");
        quoted.set("bid", quote == null ? null : Json.toNode(quote.bidPrice()));
        quoted.put("bidQty", quote == null ? 0 : quote.bidQty());
        quoted.set("ask", quote == null ? null : Json.toNode(quote.askPrice()));
        quoted.put("askQty", quote == null ? 0 : quote.askQty());
        node.put("roundLot", venue.config().instruments().stream().filter(i -> i.symbol().equals(symbol)).findFirst()
            .map(limitforge.core.Instrument::roundLot).orElse(1L));
        if (venue.lastIndication(symbol) != null && venue.lastIndication(symbol).price() != null
            && venue.phase(symbol).isCall()) {
            node.set("indication", Json.event(venue.lastIndication(symbol)));
        }
        return node;
    }

    private static JsonNode body(HttpExchange exchange) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type != null && !type.startsWith("application/json") && !type.contains("yaml")) {
            throw new IllegalArgumentException("send application/json (or YAML)");
        }
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new IllegalArgumentException("body larger than 1 MiB");
            String text = new String(bytes, StandardCharsets.UTF_8);
            JsonNode node = Json.YAML.readTree(text); // YAML is a superset of JSON
            if (node == null) throw new IllegalArgumentException("empty body");
            return node;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("cannot parse body: " + e.getOriginalMessage());
        }
    }

    private static long queryLong(URI uri, String name, long fallback) {
        String query = uri.getQuery();
        if (query == null) return fallback;
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(name)) return Long.parseLong(kv[1]);
        }
        return fallback;
    }

    private static ObjectNode error(String message) {
        ObjectNode node = Json.object();
        node.put("ok", false);
        node.put("error", message == null ? "error" : message);
        return node;
    }

    private static void json(HttpExchange exchange, int status, JsonNode body) throws IOException {
        text(exchange, status, "application/json", Json.write(body));
    }

    private static void text(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
