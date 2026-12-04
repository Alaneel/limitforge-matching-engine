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
 */
final class OrderBook {
    private final NavigableMap<BigDecimal, TreeMap<Long, Order>> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<BigDecimal, TreeMap<Long, Order>> asks = new TreeMap<>();
    private final TreeMap<Long, Order> marketBuys = new TreeMap<>();
    private final TreeMap<Long, Order> marketSells = new TreeMap<>();

    void add(Order order) {
        if (order.isMarket()) {
            markets(order.side).put(order.prioritySeq, order);
        } else {
            levels(order.side).computeIfAbsent(order.price, p -> new TreeMap<>()).put(order.prioritySeq, order);
        }
    }

    void remove(Order order) {
        if (order.isMarket()) {
            markets(order.side).remove(order.prioritySeq);
            return;
        }
        NavigableMap<BigDecimal, TreeMap<Long, Order>> side = levels(order.side);
        TreeMap<Long, Order> level = side.get(order.price);
        if (level == null) return;
        level.remove(order.prioritySeq);
        if (level.isEmpty()) side.remove(order.price);
    }

    /** Best level of a side in matching order, or null. */
    TreeMap<Long, Order> bestLevel(Side side) {
        Map.Entry<BigDecimal, TreeMap<Long, Order>> entry = levels(side).firstEntry();
        return entry == null ? null : entry.getValue();
    }

    BigDecimal bestPrice(Side side) {
        Map.Entry<BigDecimal, TreeMap<Long, Order>> entry = levels(side).firstEntry();
        return entry == null ? null : entry.getKey();
    }

    long quantityAt(Side side, BigDecimal price) {
        TreeMap<Long, Order> level = levels(side).get(price);
        return level == null ? 0 : sum(level.values());
    }

    /** Limit orders of a side in priority order (best price first, then time). */
    List<Order> limitOrders(Side side) {
        List<Order> out = new ArrayList<>();
        for (TreeMap<Long, Order> level : levels(side).values()) out.addAll(level.values());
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

    List<BookLevel> depth(Side side) {
        List<BookLevel> out = new ArrayList<>();
        for (Map.Entry<BigDecimal, TreeMap<Long, Order>> entry : levels(side).entrySet()) {
            out.add(new BookLevel(entry.getKey(), sum(entry.getValue().values()), entry.getValue().size()));
        }
        return Collections.unmodifiableList(out);
    }

    long marketQuantity(Side side) {
        return sum(markets(side).values());
    }

    /** Quantity resting ahead of this order at its own price. */
    long queueAhead(Order order) {
        if (order.isMarket()) return sum(markets(order.side).headMap(order.prioritySeq, false).values());
        TreeMap<Long, Order> level = levels(order.side).get(order.price);
        if (level == null || !level.containsKey(order.prioritySeq)) return 0;
        return sum(level.headMap(order.prioritySeq, false).values());
    }

    boolean contains(Order order) {
        if (order.isMarket()) return markets(order.side).get(order.prioritySeq) == order;
        TreeMap<Long, Order> level = levels(order.side).get(order.price);
        return level != null && level.get(order.prioritySeq) == order;
    }

    private NavigableMap<BigDecimal, TreeMap<Long, Order>> levels(Side side) {
        return side == Side.BUY ? bids : asks;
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
