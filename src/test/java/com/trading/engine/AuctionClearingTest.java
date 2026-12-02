package com.trading.engine;

import com.trading.model.Order;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static com.trading.model.Order.Side.BUY;
import static com.trading.model.Order.Side.SELL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class AuctionClearingTest {
    private static final long SEED = 0xA7C710L;
    private static final LocalTime ARRIVAL = LocalTime.of(9, 20);

    @Test
    void cumulativeLevelsMatchIndependentPerPriceRescansAcrossTwoThousandBooks() {
        Random random = new Random(SEED);
        for (int trial = 0; trial < 2_000; trial++) {
            List<Order> buys = randomOrders(random, BUY);
            List<Order> sells = randomOrders(random, SELL);
            BigDecimal reference = random.nextBoolean() ? null : BigDecimal.valueOf(9990 + random.nextInt(41), 3);
            check(buys, sells, reference, "seed " + SEED + " trial " + trial);
        }
    }

    @Test
    void explainsTheDecisiveCriterionAgainstTheStrongestAlternative() {
        example("NO_LIMIT_PRICE", null, List.of(market(BUY, 10)), List.of(market(SELL, 10)), "11");
        example("NO_CROSS", null, List.of(limit(BUY, 10, "9")), List.of(limit(SELL, 10, "10")), null);
        example("NO_CROSS", null, List.of(), List.of(limit(SELL, 10, "10.00")), null);
        example("ONLY_CANDIDATE", "10", List.of(limit(BUY, 10, "10.00")), List.of(limit(SELL, 10, "10")), null);
        example("MAX_VOLUME", "10", List.of(limit(BUY, 8, "10"), limit(BUY, 4, "11")),
            List.of(limit(SELL, 12, "10")), "11");
        example("MIN_IMBALANCE", "11", List.of(limit(BUY, 5, "11"), limit(BUY, 10, "10")),
            List.of(limit(SELL, 5, "10")), "10");

        // The low level at 9 loses on volume. Both stronger levels fill 5 with zero imbalance,
        // so only their distances (or, if equally distant, their prices) explain the winner.
        List<Order> buys = List.of(limit(BUY, 5, "12"));
        List<Order> sells = List.of(limit(SELL, 1, "9"), limit(SELL, 4, "10"));
        example("NEAREST_REFERENCE", "10", buys, sells, "10.999999999999999999999999");
        example("HIGHEST_PRICE", "12", buys, sells, "11");
        example("HIGHEST_PRICE", "12", buys, sells, null);
    }

    @Test
    void mergesEqualPricesAndCountsRemainingQuantitiesWithLongArithmetic() {
        Order partialBuy = limit(BUY, 2_000_000_000, "10.00");
        Order partialSell = limit(SELL, 2_000_000_000, "10.000");
        partialBuy.reduceQuantity(500_000_000);
        partialSell.reduceQuantity(200_000_000);
        List<Order> buys = List.of(market(BUY, 2_000_000_000), partialBuy);
        List<Order> sells = List.of(limit(SELL, 2_000_000_000, "10.0"), partialSell);
        AuctionClearing.Decision decision = check(buys, sells, null, "partial high-volume orders");
        assertEquals(1, decision.candidates().size());
        AuctionClearing.Candidate row = decision.candidates().get(0);
        assertEquals(3_500_000_000L, row.buyQuantity());
        assertEquals(3_800_000_000L, row.sellQuantity());
        assertEquals(3_500_000_000L, row.matchedQuantity());
        assertEquals(300_000_000L, row.imbalance());
        // Price discovery must not consume orders needed for the subsequent fills.
        assertEquals(1_500_000_000, partialBuy.getRemainingQuantity());
        assertEquals(1_800_000_000, partialSell.getRemainingQuantity());
    }

    private static void example(String reason, String price, List<Order> buys, List<Order> sells, String ref) {
        BigDecimal reference = ref == null ? null : new BigDecimal(ref);
        AuctionClearing.Decision result = check(buys, sells, reference, reason);
        assertEquals(reason, result.reason().toString());
        assertPrice(price == null ? null : new BigDecimal(price), result.clearingPrice(), reason);
    }

    private static AuctionClearing.Decision check(List<Order> buys, List<Order> sells,
                                                   BigDecimal reference, String label) {
        // Rescan both entire sides at each distinct price. No prefix/suffix sums or mutable book state.
        var levels = new TreeSet<BigDecimal>();
        for (List<Order> side : List.of(buys, sells)) {
            for (Order order : side) if (!order.isMarketOrder()) levels.add(order.getPrice());
        }
        List<Row> rows = new ArrayList<>();
        for (BigDecimal price : levels) {
            long buy = buys.stream().filter(o -> o.isMarketOrder() || o.getPrice().compareTo(price) >= 0)
                .mapToLong(Order::getRemainingQuantity).sum();
            long sell = sells.stream().filter(o -> o.isMarketOrder() || o.getPrice().compareTo(price) <= 0)
                .mapToLong(Order::getRemainingQuantity).sum();
            rows.add(new Row(price, buy, sell, Math.min(buy, sell), Math.abs(buy - sell)));
        }
        Winner winner = select(rows, reference);
        AuctionClearing.Decision actual = AuctionClearing.evaluate(buys, sells, reference);
        assertPrice(reference, actual.referencePrice(), label + " reference");
        assertPrice(winner.price(), actual.clearingPrice(), label + " clearing price");
        assertEquals(winner.reason(), actual.reason().toString(), label + " reason");
        assertEquals(rows.size(), actual.candidates().size(), label + " distinct price levels");
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            String at = label + " level " + row.price();
            AuctionClearing.Candidate seen = actual.candidates().get(i);
            assertPrice(row.price(), seen.price(), at);
            assertEquals(row.buy(), seen.buyQuantity(), at + " eligible buy");
            assertEquals(row.sell(), seen.sellQuantity(), at + " eligible sell");
            assertEquals(row.matched(), seen.matchedQuantity(), at + " executable");
            assertEquals(row.imbalance(), seen.imbalance(), at + " absolute imbalance");
        }
        return actual;
    }

    // Eliminate inferior alternatives one criterion at a time. The step that leaves a
    // unique winner is precisely the first distinction from the best runner-up.
    private static Winner select(List<Row> rows, BigDecimal reference) {
        if (rows.isEmpty()) return new Winner(null, "NO_LIMIT_PRICE");
        long volume = rows.stream().mapToLong(Row::matched).max().orElseThrow();
        if (volume == 0) return new Winner(null, "NO_CROSS");
        if (rows.size() == 1) return new Winner(rows.get(0).price(), "ONLY_CANDIDATE");
        List<Row> tied = rows.stream().filter(r -> r.matched() == volume).toList();
        if (tied.size() == 1) return new Winner(tied.get(0).price(), "MAX_VOLUME");
        long imbalance = tied.stream().mapToLong(Row::imbalance).min().orElseThrow();
        tied = tied.stream().filter(r -> r.imbalance() == imbalance).toList();
        if (tied.size() == 1) return new Winner(tied.get(0).price(), "MIN_IMBALANCE");
        if (reference != null) {
            BigDecimal distance = tied.stream().map(r -> r.price().subtract(reference).abs())
                .min(Comparator.naturalOrder()).orElseThrow();
            tied = tied.stream().filter(r -> r.price().subtract(reference).abs().compareTo(distance) == 0).toList();
            if (tied.size() == 1) return new Winner(tied.get(0).price(), "NEAREST_REFERENCE");
        }
        return new Winner(tied.stream().map(Row::price).max(Comparator.naturalOrder()).orElseThrow(), "HIGHEST_PRICE");
    }

    private static List<Order> randomOrders(Random random, Order.Side side) {
        List<Order> orders = new ArrayList<>();
        int size = random.nextInt(9);
        for (int i = 0; i < size; i++) {
            int quantity = random.nextInt(10) == 0 ? 1_800_000_000 : 1 + random.nextInt(80);
            BigDecimal price = BigDecimal.valueOf(998 + random.nextInt(5), 2).setScale(2 + random.nextInt(3));
            String id = side + "-" + i;
            Order order = random.nextInt(4) == 0
                ? Order.market(id, side.name(), "SIA", quantity, side, ARRIVAL)
                : Order.limit(id, side.name(), "SIA", quantity, price, side, ARRIVAL);
            if (quantity > 1 && random.nextInt(3) == 0) order.reduceQuantity(1 + random.nextInt(quantity - 1));
            orders.add(order);
        }
        return orders;
    }

    private static Order market(Order.Side side, int quantity) {
        return Order.market(side + "-M", side.name(), "SIA", quantity, side, ARRIVAL);
    }

    private static Order limit(Order.Side side, int quantity, String price) {
        return Order.limit(side + "-" + price, side.name(), "SIA", quantity, new BigDecimal(price), side, ARRIVAL);
    }

    private static void assertPrice(BigDecimal expected, BigDecimal actual, String label) {
        if (expected == null) {
            assertNull(actual, label);
        } else {
            assertNotNull(actual, label);
            assertEquals(0, expected.compareTo(actual), () -> label + ": expected " + expected + " but got " + actual);
        }
    }

    private record Row(BigDecimal price, long buy, long sell, long matched, long imbalance) {}
    private record Winner(BigDecimal price, String reason) {}
}
