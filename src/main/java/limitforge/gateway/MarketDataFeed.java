package limitforge.gateway;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import limitforge.core.BookLevel;
import limitforge.core.BookOrder;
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
 * FIX 4.4 market data: MarketDataRequest (V) in; MarketDataSnapshotFullRefresh (W),
 * MarketDataIncrementalRefresh (X) and MarketDataRequestReject (Y) out. A subscription starts with a
 * full refresh; updates are full refreshes, or incremental ones if MDUpdateType(265)=1, sent once per
 * command that changed the instrument (not once per event) and only when its content changed.
 * Trades appear in the first update after they happen. AggregatedBook(266)=N asks for an
 * order-by-order book (one entry per displayed resting order) instead of one entry per price level.
 *
 * <p>Subscriptions are only touched on the venue's event-loop thread.
 */
final class MarketDataFeed {
    /** Entry types (MDEntryType, 269) this feed can produce. */
    static final String SUPPORTED_TYPES = "01245789AB";

    private final FixGateway gateway;
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>(); // key participant + '\0' + MDReqID
    private final Set<String> dirty = new LinkedHashSet<>();
    private final Map<String, List<Event.Trade>> newTrades = new HashMap<>();
    /** Busts and corrections of earlier trades since the last flush, per instrument. */
    private final Map<String, List<Event>> newBusts = new HashMap<>();

    /** A change to an incremental feed's earlier trade entry: 1 change (a correction) or 2 delete (a bust). */
    private record Amendment(Entry entry, char action) {
    }

    MarketDataFeed(FixGateway gateway) {
        this.gateway = gateway;
    }

    /**
     * @param incremental MDUpdateType 1: one full refresh, then incremental refreshes (X)
     * @param byOrder AggregatedBook(266)=N: one book entry per displayed order, not per price level
     * @param lastSent per symbol, the entries the subscriber has now, keyed by {@link Entry#key()}
     */
    private record Subscription(String participant, SessionID sessionId, String mdReqId, List<String> symbols,
                                int depth, String types, boolean incremental, boolean byOrder,
                                Map<String, Map<String, Entry>> lastSent, java.util.Set<String> tradesSent) {
        /** Incremental subscribers are told to delete only trades they were sent. */
        Subscription(String participant, SessionID sessionId, String mdReqId, List<String> symbols, int depth,
                     String types, boolean incremental, boolean byOrder, Map<String, Map<String, Entry>> lastSent) {
            this(participant, sessionId, mdReqId, symbols, depth, types, incremental, byOrder, lastSent,
                new java.util.HashSet<>());
        }
    }

    /**
     * One market data entry. Book levels are keyed by side and price, the orders of an order-by-order
     * book by side and order id; everything else by type.
     *
     * @param id MDEntryID (278): a trade's id, or an order's
     * @param orderId OrderID (37) of an order-by-order book entry
     * @param priority the order's time priority (not sent): a new one means it lost its place in the queue
     */
    private record Entry(char type, BigDecimal price, Long size, Integer orders, Integer position, String text,
                         java.time.LocalTime time, String session, String id, String orderId, Long priority) {
        Entry(char type, BigDecimal price, Long size, Integer orders, Integer position, String text,
              java.time.LocalTime time, String session) {
            this(type, price, size, orders, position, text, time, session, null);
        }

        Entry(char type, BigDecimal price, Long size, Integer orders, Integer position, String text,
              java.time.LocalTime time, String session, String id) {
            this(type, price, size, orders, position, text, time, session, id, null, null);
        }

        String key() {
            if (type == '0' || type == '1') return orderId != null ? type + "#" + orderId : type + price.toPlainString();
            return String.valueOf(type);
        }

        /**
         * The same order, now at the back of a queue: a new price or a new time priority (a size
         * increase, a fresh iceberg peak). Feeds delete it and add it again rather than change it.
         */
        boolean requeued(Entry before) {
            return orderId != null && before != null
                && (!java.util.Objects.equals(priority, before.priority) || price.compareTo(before.price) != 0);
        }

        /**
         * Same content, ignoring the level's position (which shifts when a better level appears). The
         * trading session (625) counts, so a phase change alone reaches subscribers.
         */
        boolean sameAs(Entry other) {
            return other != null && java.util.Objects.equals(price, other.price) && java.util.Objects.equals(size, other.size)
                && java.util.Objects.equals(orders, other.orders) && java.util.Objects.equals(text, other.text)
                && java.util.Objects.equals(session, other.session);
        }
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
        int updateType = request.isSetField(265) ? request.getInt(265) : 0;
        if (updateType != 0 && updateType != 1) {
            reject(participant, sessionId, mdReqId, '6', "MDUpdateType(265) must be 0 (full refresh) or 1 (incremental)");
            return;
        }
        String aggregated = request.isSetField(266) ? request.getString(266) : "Y";
        if (!aggregated.equals("Y") && !aggregated.equals("N")) {
            reject(participant, sessionId, mdReqId, '7', "AggregatedBook(266) must be Y (price levels) or N (order by order)");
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
            subscription == '1' && updateType == 1, aggregated.equals("N"), new HashMap<>());
        for (String symbol : symbols) send(sub, symbol, venue, List.of(), true);
        if (subscription == '1') subscriptions.put(key, sub);
    }

    void disconnected(String participant) {
        subscriptions.values().removeIf(sub -> sub.participant().equals(participant));
    }

    void reset() {
        newTrades.clear();
        newBusts.clear();
        dirty.clear();
        for (Subscription sub : subscriptions.values()) {
            sub.lastSent().clear();
            sub.tradesSent().clear();
            dirty.addAll(sub.symbols());
        }
    }

    // ------------------------------------------------------------------ updates

    void onEvent(Event event) {
        // Trades of an earlier day cannot be busted, so nobody needs to remember them.
        if (event instanceof Event.DayStarted) subscriptions.values().forEach(sub -> sub.tradesSent().clear());
        if (event.symbol() == null || event instanceof Event.OrderRejected || event instanceof Event.CancelRejected) return;
        dirty.add(event.symbol());
        if (event instanceof Event.Trade trade) newTrades.computeIfAbsent(trade.symbol(), s -> new ArrayList<>()).add(trade);
        if (event instanceof Event.TradeBusted || event instanceof Event.TradeCorrected) {
            newBusts.computeIfAbsent(event.symbol(), s -> new ArrayList<>()).add(event);
        }
    }

    /** Sends a snapshot to every subscriber of every instrument that changed since the last flush. */
    void flush(Venue venue) {
        if (dirty.isEmpty()) return;
        for (String symbol : dirty) {
            List<Event.Trade> trades = newTrades.getOrDefault(symbol, List.of());
            List<Event> busts = newBusts.getOrDefault(symbol, List.of());
            for (Subscription sub : subscriptions.values()) {
                if (sub.symbols().contains(symbol)) send(sub, symbol, venue, trades, busts, false);
            }
        }
        dirty.clear();
        newTrades.clear();
        newBusts.clear();
    }

    // ------------------------------------------------------------------ messages

    private void send(Subscription sub, String symbol, Venue venue, List<Event.Trade> trades, boolean always) {
        send(sub, symbol, venue, trades, List.of(), always);
    }

    private void send(Subscription sub, String symbol, Venue venue, List<Event.Trade> trades,
                      List<Event> busts, boolean always) {
        String session = sessionSubId(venue.phase(symbol));
        Map<String, Entry> current = entries(sub, symbol, venue, session);
        Map<String, Entry> previous = sub.lastSent().get(symbol);
        List<Entry> tradeEntries = new ArrayList<>();
        if (sub.types().indexOf('2') >= 0) {
            for (Event.Trade trade : trades) {
                tradeEntries.add(new Entry('2', trade.price(), trade.quantity(), null, null, null, trade.time(), session,
                    "T" + trade.tradeId()));
            }
        }
        // A busted trade is withdrawn from incremental feeds and a corrected one changed, for subscribers
        // that were sent it (full refreshes show only the corrected statistics).
        List<Amendment> withdrawn = new ArrayList<>();
        if (sub.types().indexOf('2') >= 0 && sub.incremental()) {
            for (Event event : busts) {
                if (event instanceof Event.TradeBusted bust) {
                    if (!sub.tradesSent().remove("T" + bust.tradeId())) continue;
                    withdrawn.add(new Amendment(new Entry('2', bust.price(), bust.quantity(), null, null, null, null, session,
                        "T" + bust.tradeId()), '2'));
                } else if (event instanceof Event.TradeCorrected correction) {
                    if (!sub.tradesSent().contains("T" + correction.tradeId())) continue;
                    withdrawn.add(new Amendment(new Entry('2', correction.price(), correction.quantity(), null, null, null, null,
                        session, "T" + correction.tradeId()), '1'));
                }
            }
        }
        boolean changed = previous == null || !sameContent(previous, current, sub.incremental());
        if (!always && !changed && tradeEntries.isEmpty() && withdrawn.isEmpty()) return;
        sub.lastSent().put(symbol, current);
        if (sub.incremental()) for (Entry trade : tradeEntries) sub.tradesSent().add(trade.id());
        // A first update, or the first after a venue reset, is a full refresh even for incremental subscribers.
        Message message = always || !sub.incremental() || previous == null
            ? fullRefresh(sub, symbol, current, tradeEntries, session)
            : incrementalRefresh(sub, symbol, previous, current, tradeEntries, withdrawn, session);
        if (message == null) return;
        gateway.deliver(sub.participant(), sub.sessionId(), message);
    }

    private Map<String, Entry> entries(Subscription sub, String symbol, Venue venue, String session) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        String types = sub.types();
        for (Side side : Side.values()) {
            char type = side == Side.BUY ? '0' : '1';
            if (types.indexOf(type) < 0) continue;
            if (sub.byOrder()) orders(entries, venue.displayedOrders(symbol, side), type, sub.depth(), session);
            else levels(entries, venue.depth(symbol, side), type, sub.depth(), session);
        }
        InstrumentStats stats = venue.stats(symbol);
        if (types.indexOf('4') >= 0) price(entries, '4', stats.openPrice(), session);
        if (types.indexOf('5') >= 0) price(entries, '5', stats.closePrice(), session);
        if (types.indexOf('7') >= 0) price(entries, '7', stats.high(), session);
        if (types.indexOf('8') >= 0) price(entries, '8', stats.low(), session);
        if (types.indexOf('9') >= 0) price(entries, '9', stats.vwap(), session);
        if (types.indexOf('B') >= 0 && stats.volume() > 0) put(entries, new Entry('B', null, stats.volume(), null, null, null, null, session));
        Event.AuctionIndication indication = venue.lastIndication(symbol);
        if (types.indexOf('A') >= 0 && indication != null && indication.price() != null && venue.phase(symbol).isCall()) {
            put(entries, new Entry('A', indication.price(), indication.surplusQty(), null, null, "paired " + indication.pairedQty()
                + ", surplus " + (indication.surplusSide() == null ? "none" : indication.surplusSide().name()), null, session));
        }
        return entries;
    }

    /**
     * @param queues whether an order that lost its place counts as a change even if every field sent
     *     is the same (incremental subscribers are told; a full refresh would look identical)
     */
    private static boolean sameContent(Map<String, Entry> a, Map<String, Entry> b, boolean queues) {
        if (!a.keySet().equals(b.keySet())) return false;
        for (Map.Entry<String, Entry> e : a.entrySet()) {
            Entry other = b.get(e.getKey());
            if (!e.getValue().sameAs(other) || !java.util.Objects.equals(e.getValue().position(), other.position())) return false;
            if (queues && e.getValue().requeued(other)) return false;
        }
        return true;
    }

    private Message fullRefresh(Subscription sub, String symbol, Map<String, Entry> current, List<Entry> trades,
                                String session) {
        MarketDataSnapshotFullRefresh snapshot = new MarketDataSnapshotFullRefresh();
        snapshot.setString(262, sub.mdReqId());
        snapshot.setString(55, symbol);
        List<Entry> all = new ArrayList<>(current.values());
        all.addAll(trades);
        if (all.isEmpty()) snapshot.setInt(268, 0);
        for (Entry entry : all) {
            Group group = new MarketDataSnapshotFullRefresh.NoMDEntries();
            fill(group, entry, session, true);
            snapshot.addGroup(group);
        }
        return snapshot;
    }

    /**
     * MDUpdateAction (279): 0 new, 1 change, 2 delete. Book levels are identified by side and price
     * (no MDEntryPositionNo), other entries by type. Trades are new entries with their trade id as
     * MDEntryID (278); a busted trade is deleted by that id with DeleteReason (285) 0, and a corrected
     * one changed (279=1) to its new price.
     *
     * <p>Orders of an order-by-order book are identified by MDEntryID = OrderID (37) = the venue
     * order id. A smaller displayed size that keeps its place is a change; an order that loses its
     * place is deleted and added again under the same id (FIX allows reuse of a deleted MDEntryID).
     * Deletes come first; new orders follow in priority order with MDEntryPositionNo (290) giving
     * their place in their price level's queue (1 is first), so inserting them in turn rebuilds it.
     */
    private Message incrementalRefresh(Subscription sub, String symbol, Map<String, Entry> previous,
                                       Map<String, Entry> current, List<Entry> trades, List<Amendment> withdrawn,
                                       String session) {
        quickfix.fix44.MarketDataIncrementalRefresh refresh = new quickfix.fix44.MarketDataIncrementalRefresh();
        refresh.setString(262, sub.mdReqId());
        int count = 0;
        for (Entry old : previous.values()) {
            Entry now = current.get(old.key());
            if (now != null && !now.requeued(old)) continue;
            refresh.addGroup(incremental(symbol, old, '2', session));
            count++;
        }
        for (Entry entry : current.values()) {
            Entry old = previous.get(entry.key());
            if (entry.requeued(old)) old = null; // deleted above: added again at its new place
            if (entry.sameAs(old)) continue;
            Group group = incremental(symbol, entry, old == null ? '0' : '1', session);
            if (old == null && entry.orderId() != null) group.setInt(290, entry.position());
            refresh.addGroup(group);
            count++;
        }
        for (Entry trade : trades) {
            refresh.addGroup(incremental(symbol, trade, '0', session));
            count++;
        }
        for (Amendment amendment : withdrawn) {
            Group group = incremental(symbol, amendment.entry(), amendment.action(), session);
            if (amendment.action() == '2') group.setChar(285, '0'); // DeleteReason: cancellation / trade bust
            refresh.addGroup(group);
            count++;
        }
        return count == 0 ? null : refresh;
    }

    private Group incremental(String symbol, Entry entry, char action, String session) {
        Group group = new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        group.setChar(279, action);
        group.setChar(269, entry.type());
        group.setString(55, symbol);
        if (entry.id() != null) group.setString(278, entry.id()); // MDEntryID: a trade's or an order's id
        if (entry.orderId() != null) group.setString(37, entry.orderId());
        if (action == '2') {
            if (entry.price() != null && (entry.type() == '0' || entry.type() == '1' || entry.id() != null)) {
                group.setString(270, entry.price().toPlainString());
            }
            group.setString(625, session);
            return group;
        }
        fill(group, entry, session, false);
        return group;
    }

    private void fill(Group group, Entry entry, String session, boolean withPosition) {
        if (!group.isSetField(269)) group.setChar(269, entry.type());
        if (entry.price() != null) group.setString(270, entry.price().toPlainString());
        if (entry.size() != null) group.setString(271, Long.toString(entry.size()));
        if (entry.time() != null) {
            group.setUtcDateOnly(272, gateway.tradeDate()); // MDEntryDate: the trading day
            group.setUtcTimeOnly(273, entry.time());
        }
        group.setString(625, session);
        if (entry.orders() != null) group.setInt(346, entry.orders());
        if (entry.orderId() != null) group.setString(37, entry.orderId());
        if (withPosition && entry.position() != null) group.setInt(290, entry.position());
        if (entry.text() != null) group.setString(58, entry.text());
    }

    private static void levels(Map<String, Entry> entries, List<BookLevel> levels, char type, int depth, String session) {
        int count = depth == 0 ? levels.size() : Math.min(depth, levels.size());
        for (int i = 0; i < count; i++) {
            BookLevel level = levels.get(i);
            put(entries, new Entry(type, level.price(), level.quantity(), level.orders(), i + 1, null, null, session));
        }
    }

    /**
     * One entry per displayed order, in priority order. MarketDepth still counts price levels: every
     * order at the best {@code depth} prices. The position is the order's place in its level's queue.
     */
    private static void orders(Map<String, Entry> entries, List<BookOrder> orders, char type, int depth, String session) {
        BigDecimal level = null;
        int levels = 0;
        int position = 0;
        for (BookOrder order : orders) {
            if (level == null || order.price().compareTo(level) != 0) {
                if (depth != 0 && levels == depth) break;
                level = order.price();
                levels++;
                position = 0;
            }
            position++;
            String id = Long.toString(order.orderId());
            put(entries, new Entry(type, order.price(), order.quantity(), null, position, null, null, session, id, id,
                order.priority()));
        }
    }

    private static void price(Map<String, Entry> entries, char type, BigDecimal value, String session) {
        if (value != null) put(entries, new Entry(type, value, null, null, null, null, null, session));
    }

    private static void put(Map<String, Entry> entries, Entry entry) {
        entries.put(entry.key(), entry);
    }

    /**
     * TradingSessionSubID (625): 2 opening auction, 3 continuous, 4 closing auction, 5 post-trading,
     * 7 quiescent, 9 unscheduled intraday auction (a volatility interruption; value from later FIX
     * versions, as FIX 4.4 leaves 625 open).
     */
    static String sessionSubId(Phase phase) {
        return switch (phase) {
            case OPENING_CALL -> "2";
            case CONTINUOUS -> "3";
            case CLOSING_CALL -> "4";
            case CLOSED -> "5";
            case HALTED -> "7";
            case VOLATILITY_INTERRUPTION -> "9";
            case PRE_MARKET -> "1";
            case POST_MARKET -> "5";
        };
    }

    private void reject(String participant, SessionID sessionId, String mdReqId, char reason, String text) {
        Message reject = new quickfix.fix44.MarketDataRequestReject();
        reject.setString(262, mdReqId);
        reject.setChar(281, reason);
        reject.setString(58, text);
        gateway.deliver(participant, sessionId, reject);
    }
}
