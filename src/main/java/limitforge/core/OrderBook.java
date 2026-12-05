package limitforge.core;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Price levels for one instrument. Within a level, orders are kept in time priority by their
 * priority sequence (which a priority-losing amendment renews). Market orders only rest here
 * during call phases, ahead of all limit orders. Quantities reported from here are what is
 * displayed: iceberg orders count with their current peak.
 *
 * <p>Each price level keeps a running total of displayed quantity, so an order's quantity or peak
 * must not change while it is in the book: remove it, change it, add it back (its priority
 * sequence, and so its place, is kept).
 */
final class OrderBook {
    private final NavigableMap<BigDecimal, TreeMap<Long, Order>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<BigDecimal, TreeMap<Long, Order>> asks = new TreeMap<>();
    private final TreeMap<Long, Order> marketBuys = new TreeMap<>();
    private final TreeMap<Long, Order> marketSells = new TreeMap<>();
    private final Map<BigDecimal, Long> bidTotals = new java.util.HashMap<>();
    private final Map<BigDecimal, Long> askTotals = new java.util.HashMap<>();
    /** Full remaining quantity per level (icebergs' hidden part included), for auction indications. */
    private final Map<BigDecimal, Long> bidFull = new java.util.HashMap<>();
    private final Map<BigDecimal, Long> askFull = new java.util.HashMap<>();
    private final long[] marketFull = new long[2]; // [buy, sell]

    void add(Order order) {
        if (order.isMarket()) {
            markets(order.side).put(order.prioritySeq, order);
            marketFull[order.side.ordinal()] += order.leavesQty;
        } else {
            levels(order.side).computeIfAbsent(order.price, p -> new TreeMap<>()).put(order.prioritySeq, order);
            totals(order.side).merge(order.price, order.displayed(), Long::sum);
            full(order.side).merge(order.price, order.leavesQty, Long::sum);
        }
    }

    void remove(Order order) {
        if (order.price == null && !order.isMarket()) return; // a midpoint peg waiting for a midpoint
        if (order.isMarket()) {
            if (markets(order.side).remove(order.prioritySeq) != null) marketFull[order.side.ordinal()] -= order.leavesQty;
            return;
        }
        NavigableMap<BigDecimal, TreeMap<Long, Order>> side = levels(order.side);
        TreeMap<Long, Order> level = side.get(order.price);
        if (level == null || level.remove(order.prioritySeq) == null) return;
        if (level.isEmpty()) {
            side.remove(order.price);
            totals(order.side).remove(order.price);
            full(order.side).remove(order.price);
        } else {
            totals(order.side).merge(order.price, -order.displayed(), Long::sum);
            full(order.side).merge(order.price, -order.leavesQty, Long::sum);
        }
    }

    /** Best level of a side in matching order, or null. */
    TreeMap<Long, Order> bestLevel(Side side) {
        Map.Entry<BigDecimal, TreeMap<Long, Order>> entry = levels(side).firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Best price of a side for matching: hidden midpoint pegs included. */
    BigDecimal bestPrice(Side side) {
        Map.Entry<BigDecimal, TreeMap<Long, Order>> entry = levels(side).firstEntry();
        return entry == null ? null : entry.getKey();
    }

    /** Best displayed price of a side (what market data shows), or null: levels holding only midpoint pegs are skipped. */
    BigDecimal displayedBestPrice(Side side) {
        for (Map.Entry<BigDecimal, Long> entry : levelTotalsInOrder(side)) {
            if (entry.getValue() > 0) return entry.getKey();
        }
        return null;
    }

    /** A side's quote: a price, and the size shown there. */
    record Quote(BigDecimal price, long quantity) {
    }

    /**
     * A side's round-lot quote, or null if its displayed interest does not add up to a round lot: the
     * least aggressive price at which the displayed interest at and better than it adds up to one,
     * and that interest rounded down to whole round lots. With a round lot of one lot it is the best
     * displayed price and the quantity there.
     */
    Quote quote(Side side, long roundLot) {
        long total = 0;
        for (Map.Entry<BigDecimal, Long> entry : levelTotalsInOrder(side)) {
            total += entry.getValue();
            if (total >= roundLot) return new Quote(entry.getKey(), total / roundLot * roundLot);
        }
        return null;
    }

    private Iterable<Map.Entry<BigDecimal, Long>> levelTotalsInOrder(Side side) {
        return () -> levels(side).keySet().stream()
            .map(price -> Map.entry(price, totals(side).get(price))).iterator();
    }

    long quantityAt(Side side, BigDecimal price) {
        return totals(side).getOrDefault(price, 0L);
    }

    /** Limit orders of a side in priority order (best price first, then time). */
    List<Order> limitOrders(Side side) {
        List<Order> out = new ArrayList<>();
        for (TreeMap<Long, Order> level : levels(side).values()) out.addAll(level.values());
        return out;
    }

    /** Limit orders of a side in priority order, without copying the book. */
    Iterable<Order> limitOrdersInPriority(Side side) {
        return () -> levels(side).values().stream().flatMap(level -> level.values().stream()).iterator();
    }

    /**
     * Auction interest of a side aggregated by price: the market order total first (price null),
     * then each level's full remaining quantity. O(levels), so indications stay cheap in deep books.
     */
    List<AuctionClearing.Interest> aggregatedInterest(Side side) {
        List<AuctionClearing.Interest> out = new ArrayList<>();
        long market = marketFull[side.ordinal()];
        if (market > 0) out.add(new AuctionClearing.Interest(null, market));
        for (BigDecimal price : levels(side).keySet()) out.add(new AuctionClearing.Interest(price, full(side).get(price)));
        return out;
    }

    /** Resting market orders of a side in time priority. */
    List<Order> marketOrders(Side side) {
        return new ArrayList<>(markets(side).values());
    }

    /** All orders of a side in auction priority: market orders, then limit orders. */
    List<Order> allOrders(Side side) {
        List<Order> out = marketOrders(side);
        out.addAll(limitOrders(side));
        return out;
    }

    /** Displayed levels: midpoint pegs and hidden orders are neither counted nor shown. */
    List<BookLevel> depth(Side side) {
        List<BookLevel> out = new ArrayList<>();
        for (Map.Entry<BigDecimal, TreeMap<Long, Order>> entry : levels(side).entrySet()) {
            long total = totals(side).get(entry.getKey());
            if (total == 0) continue; // only hidden orders here
            int orders = 0;
            for (Order order : entry.getValue().values()) if (!order.isHidden()) orders++;
            out.add(new BookLevel(entry.getKey(), total, orders));
        }
        return Collections.unmodifiableList(out);
    }

    /** Displayed orders of a side in priority order: hidden orders and midpoint pegs are left out. */
    List<BookOrder> displayedOrders(Side side) {
        List<BookOrder> out = new ArrayList<>();
        for (TreeMap<Long, Order> level : levels(side).values()) {
            for (Order order : level.values()) {
                long shown = order.displayed();
                if (shown > 0) out.add(new BookOrder(order.orderId, order.price, shown, order.prioritySeq));
            }
        }
        return Collections.unmodifiableList(out);
    }

    long marketQuantity(Side side) {
        return sum(markets(side).values());
    }

    /**
     * Displayed quantity resting ahead of this order at its own price. Walks in from both ends of
     * the queue at once, so it costs O(min(orders ahead, orders behind)): new orders join at the
     * back and fills happen at the front, so the common cases are cheap even in a deep level.
     */
    long queueAhead(Order order) {
        if (order.isMarket()) return sum(markets(order.side).headMap(order.prioritySeq, false).values());
        if (order.price == null) return 0;
        TreeMap<Long, Order> level = levels(order.side).get(order.price);
        if (level == null || !level.containsKey(order.prioritySeq)) return 0;
        java.util.Iterator<Order> ahead = level.headMap(order.prioritySeq, false).values().iterator();
        java.util.Iterator<Order> behind = level.tailMap(order.prioritySeq, false).descendingMap().values().iterator();
        long aheadSum = 0;
        long behindSum = 0;
        while (true) {
            if (!ahead.hasNext()) return aheadSum;
            if (!behind.hasNext()) return totals(order.side).get(order.price) - order.displayed() - behindSum;
            aheadSum += ahead.next().displayed();
            behindSum += behind.next().displayed();
        }
    }

    boolean contains(Order order) {
        if (order.isMarket()) return markets(order.side).get(order.prioritySeq) == order;
        if (order.price == null) return false;
        TreeMap<Long, Order> level = levels(order.side).get(order.price);
        return level != null && level.get(order.prioritySeq) == order;
    }

    private NavigableMap<BigDecimal, TreeMap<Long, Order>> levels(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** For tests: recomputes every level total and fails if a running total has drifted. */
    void verifyTotals() {
        for (Side side : Side.values()) {
            for (Map.Entry<BigDecimal, TreeMap<Long, Order>> entry : levels(side).entrySet()) {
                long actual = sum(entry.getValue().values());
                Long kept = totals(side).get(entry.getKey());
                if (kept == null || kept != actual) {
                    throw new IllegalStateException(side + " level " + entry.getKey() + " total " + kept + " but orders sum to " + actual);
                }
            }
            if (totals(side).size() != levels(side).size()) throw new IllegalStateException(side + " totals for empty levels");
            for (Map.Entry<BigDecimal, TreeMap<Long, Order>> entry : levels(side).entrySet()) {
                long actual = 0;
                for (Order order : entry.getValue().values()) actual += order.leavesQty;
                if (!Long.valueOf(actual).equals(full(side).get(entry.getKey()))) {
                    throw new IllegalStateException(side + " level " + entry.getKey() + " full " + full(side).get(entry.getKey())
                        + " but orders sum to " + actual);
                }
            }
            long markets = 0;
            for (Order order : markets(side).values()) markets += order.leavesQty;
            if (markets != marketFull[side.ordinal()]) throw new IllegalStateException(side + " market total drifted");
        }
    }

    private Map<BigDecimal, Long> full(Side side) {
        return side == Side.BUY ? bidFull : askFull;
    }

    private Map<BigDecimal, Long> totals(Side side) {
        return side == Side.BUY ? bidTotals : askTotals;
    }

    private TreeMap<Long, Order> markets(Side side) {
        return side == Side.BUY ? marketBuys : marketSells;
    }

    /** Displayed quantity: iceberg orders count with their current peak only. */
    private static long sum(Iterable<Order> orders) {
        long total = 0;
        for (Order order : orders) total += order.displayed();
        return total;
    }
}
