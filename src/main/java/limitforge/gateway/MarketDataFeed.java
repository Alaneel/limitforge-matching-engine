package limitforge.gateway;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import limitforge.core.BookLevel;
import limitforge.core.Event;
import limitforge.core.InstrumentStats;
import limitforge.core.Phase;
import limitforge.core.Side;
import limitforge.core.Venue;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.Message;
import quickfix.SessionID;
import quickfix.fix44.MarketDataSnapshotFullRefresh;

/**
 * FIX 4.4 market data: MarketDataRequest (V) in; MarketDataSnapshotFullRefresh (W) and
 * MarketDataRequestReject (Y) out. Every update is a full refresh of the subscribed entry types,
 * sent once per command that changed the instrument (not once per event) and only when its content
 * changed. Trades appear in the first snapshot after they happen.
 *
 * <p>Subscriptions are only touched on the venue's event-loop thread.
 */
final class MarketDataFeed {
    /** Entry types (MDEntryType, 269) this feed can produce. */
    static final String SUPPORTED_TYPES = "0124579AB";

    private final FixGateway gateway;
    private final LocalDate sessionDate;
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>(); // key participant + '\0' + MDReqID
    private final Set<String> dirty = new LinkedHashSet<>();
    private final Map<String, List<Event.Trade>> newTrades = new HashMap<>();

    MarketDataFeed(FixGateway gateway, LocalDate sessionDate) {
        this.gateway = gateway;
        this.sessionDate = sessionDate;
    }

    private record Subscription(String participant, SessionID sessionId, String mdReqId, List<String> symbols,
                                int depth, String types, Map<String, String> lastSent) {
    }

    // ------------------------------------------------------------------ requests

    void request(Message request, String participant, SessionID sessionId, Venue venue) throws FieldNotFound {
        String mdReqId = request.getString(262);
        char subscription = request.getChar(263);
        String key = participant + '\0' + mdReqId;
        if (subscription == '2') {
            subscriptions.remove(key);
            return;
        }
        if (subscription != '0' && subscription != '1') {
            reject(participant, sessionId, mdReqId, '4', "SubscriptionRequestType(263) must be 0, 1 or 2");
            return;
        }
        if (subscriptions.containsKey(key)) {
            reject(participant, sessionId, mdReqId, '1', "MDReqID " + mdReqId + " is already subscribed");
            return;
        }
        int depth = request.getInt(264);
        if (depth < 0) {
            reject(participant, sessionId, mdReqId, '5', "MarketDepth(264) must be 0 (full book) or a number of levels");
            return;
        }
        if (request.isSetField(265) && request.getInt(265) != 0) {
            reject(participant, sessionId, mdReqId, '6', "Only full refresh is supported: MDUpdateType(265)=0");
            return;
        }
        StringBuilder types = new StringBuilder();
        for (int i = 1; i <= request.getGroupCount(267); i++) {
            char type = request.getGroup(i, 267).getChar(269);
            if (SUPPORTED_TYPES.indexOf(type) < 0) {
                reject(participant, sessionId, mdReqId, '8', "MDEntryType(269)=" + type + " is not supported; use any of "
                    + String.join(",", SUPPORTED_TYPES.split("")));
                return;
            }
            if (types.indexOf(String.valueOf(type)) < 0) types.append(type);
        }
        List<String> symbols = new ArrayList<>();
        for (int i = 1; i <= request.getGroupCount(146); i++) {
            Group related = request.getGroup(i, 146);
            String symbol = related.getString(55);
            if (!venue.symbols().contains(symbol)) {
                reject(participant, sessionId, mdReqId, '0', "Unknown symbol " + symbol);
                return;
            }
            symbols.add(symbol);
        }
        Subscription sub = new Subscription(participant, sessionId, mdReqId, symbols, depth, types.toString(),
            new HashMap<>());
        for (String symbol : symbols) send(sub, symbol, venue, List.of(), true);
        if (subscription == '1') subscriptions.put(key, sub);
    }

    void disconnected(String participant) {
        subscriptions.values().removeIf(sub -> sub.participant().equals(participant));
    }

    void reset() {
        newTrades.clear();
        dirty.clear();
        for (Subscription sub : subscriptions.values()) {
            sub.lastSent().clear();
            dirty.addAll(sub.symbols());
        }
    }

    // ------------------------------------------------------------------ updates

    void onEvent(Event event) {
        if (event.symbol() == null || event instanceof Event.OrderRejected || event instanceof Event.CancelRejected) return;
        dirty.add(event.symbol());
        if (event instanceof Event.Trade trade) newTrades.computeIfAbsent(trade.symbol(), s -> new ArrayList<>()).add(trade);
    }

    /** Sends a snapshot to every subscriber of every instrument that changed since the last flush. */
    void flush(Venue venue) {
        if (dirty.isEmpty()) return;
        for (String symbol : dirty) {
            List<Event.Trade> trades = newTrades.getOrDefault(symbol, List.of());
            for (Subscription sub : subscriptions.values()) {
                if (sub.symbols().contains(symbol)) send(sub, symbol, venue, trades, false);
            }
        }
        dirty.clear();
        newTrades.clear();
    }

    // ------------------------------------------------------------------ messages

    private void send(Subscription sub, String symbol, Venue venue, List<Event.Trade> trades, boolean always) {
        MarketDataSnapshotFullRefresh snapshot = new MarketDataSnapshotFullRefresh();
        snapshot.setString(262, sub.mdReqId());
        snapshot.setString(55, symbol);
        String session = sessionSubId(venue.phase(symbol));
        List<Group> entries = new ArrayList<>();
        String types = sub.types();
        if (types.indexOf('0') >= 0) levels(entries, venue.depth(symbol, Side.BUY), '0', sub.depth(), session);
        if (types.indexOf('1') >= 0) levels(entries, venue.depth(symbol, Side.SELL), '1', sub.depth(), session);
        InstrumentStats stats = venue.stats(symbol);
        if (types.indexOf('4') >= 0) price(entries, '4', stats.openPrice(), session);
        if (types.indexOf('5') >= 0) price(entries, '5', stats.closePrice(), session);
        if (types.indexOf('7') >= 0) price(entries, '7', stats.high(), session);
        if (types.indexOf('8') >= 0) price(entries, '8', stats.low(), session);
        if (types.indexOf('9') >= 0) price(entries, '9', stats.vwap(), session);
        if (types.indexOf('B') >= 0 && stats.volume() > 0) {
            Group entry = entry('B', session);
            entry.setString(271, Long.toString(stats.volume()));
            entries.add(entry);
        }
        Event.AuctionIndication indication = venue.lastIndication(symbol);
        if (types.indexOf('A') >= 0 && indication != null && indication.price() != null && venue.phase(symbol).isCall()) {
            Group entry = entry('A', session);
            entry.setString(270, indication.price().toPlainString());
            entry.setString(271, Long.toString(indication.surplusQty()));
            entry.setString(58, "paired " + indication.pairedQty() + ", surplus "
                + (indication.surplusSide() == null ? "none" : indication.surplusSide().name()));
            entries.add(entry);
        }
        String content = describe(entries);
        boolean changed = !content.equals(sub.lastSent().get(symbol));
        if (types.indexOf('2') >= 0) {
            for (Event.Trade trade : trades) {
                Group entry = entry('2', session);
                entry.setString(270, trade.price().toPlainString());
                entry.setString(271, Long.toString(trade.quantity()));
                entry.setUtcTimeOnly(273, trade.time());
                entries.add(entry);
            }
        }
        boolean hasTrades = types.indexOf('2') >= 0 && !trades.isEmpty();
        if (!always && !changed && !hasTrades) return;
        sub.lastSent().put(symbol, content);
        if (entries.isEmpty()) {
            snapshot.setInt(268, 0);
        } else {
            for (Group entry : entries) snapshot.addGroup(entry);
        }
        snapshot.getHeader().setUtcTimeStamp(52, LocalDateTime.of(sessionDate, venue.now()), true);
        gateway.deliver(sub.participant(), sub.sessionId(), snapshot);
    }

    private static void levels(List<Group> entries, List<BookLevel> levels, char type, int depth, String session) {
        int count = depth == 0 ? levels.size() : Math.min(depth, levels.size());
        for (int i = 0; i < count; i++) {
            BookLevel level = levels.get(i);
            Group entry = entry(type, session);
            entry.setString(270, level.price().toPlainString());
            entry.setString(271, Long.toString(level.quantity()));
            entry.setInt(346, level.orders());
            entry.setInt(290, i + 1);
            entries.add(entry);
        }
    }

    private static void price(List<Group> entries, char type, BigDecimal value, String session) {
        if (value == null) return;
        Group entry = entry(type, session);
        entry.setString(270, value.toPlainString());
        entries.add(entry);
    }

    private static Group entry(char type, String session) {
        Group entry = new MarketDataSnapshotFullRefresh.NoMDEntries();
        entry.setChar(269, type);
        entry.setString(625, session);
        return entry;
    }

    /** TradingSessionSubID (625): 2 opening auction, 3 continuous, 4 closing auction, 5 post-trading, 7 quiescent. */
    private static String sessionSubId(Phase phase) {
        return switch (phase) {
            case OPENING_CALL -> "2";
            case CONTINUOUS -> "3";
            case CLOSING_CALL -> "4";
            case CLOSED -> "5";
            case HALTED -> "7";
        };
    }

    private static String describe(List<Group> entries) {
        StringBuilder text = new StringBuilder();
        for (Group entry : entries) text.append(entry).append('|');
        return text.toString();
    }

    private void reject(String participant, SessionID sessionId, String mdReqId, char reason, String text) {
        Message reject = new quickfix.fix44.MarketDataRequestReject();
        reject.setString(262, mdReqId);
        reject.setChar(281, reason);
        reject.setString(58, text);
        gateway.deliver(participant, sessionId, reject);
    }
}
