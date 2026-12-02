package com.trading.engine;

import com.trading.model.Order;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Evaluates a call auction without changing orders, positions, or engine state. */
public final class AuctionClearing {
    private static final Reason[] RANKING_RULES = {
        Reason.MAX_VOLUME, Reason.MIN_IMBALANCE, Reason.NEAREST_REFERENCE, Reason.HIGHEST_PRICE
    };

    private AuctionClearing() {
    }

    /**
     * Aggregates remaining quantities once, then sweeps numeric price levels in
     * ascending order. Market quantities are eligible at every candidate price.
     * Equal numeric prices retain the first representation encountered in buys,
     * then sells. A non-positive reference is absent, as in the matching engine.
     * Each iterable must contain admitted orders for the same instrument and
     * its corresponding side; the caller supplies that partition.
     *
     * @return candidate rows and the winning price, or a null price when no
     *         positive executable volume exists
     */
    public static Decision evaluate(Iterable<Order> buys, Iterable<Order> sells, BigDecimal referencePrice) {
        Objects.requireNonNull(buys, "buys");
        Objects.requireNonNull(sells, "sells");
        BigDecimal reference = referencePrice != null && referencePrice.signum() > 0
            ? referencePrice : null;
        TreeMap<BigDecimal, Quantities> levels = new TreeMap<>();
        long executableBuys = 0;
        for (Order order : buys) {
            long quantity = order.getRemainingQuantity();
            executableBuys = Math.addExact(executableBuys, quantity);
            if (!order.isMarketOrder()) {
                Quantities level = levels.computeIfAbsent(order.getPrice(), ignored -> new Quantities());
                level.buys = Math.addExact(level.buys, quantity);
            }
        }
        long executableSells = 0;
        for (Order order : sells) {
            long quantity = order.getRemainingQuantity();
            if (order.isMarketOrder()) {
                executableSells = Math.addExact(executableSells, quantity);
            } else {
                Quantities level = levels.computeIfAbsent(order.getPrice(), ignored -> new Quantities());
                level.sells = Math.addExact(level.sells, quantity);
            }
        }
        if (levels.isEmpty()) {
            return new Decision(reference, null, Reason.NO_LIMIT_PRICE, List.of());
        }

        List<Candidate> candidates = new ArrayList<>(levels.size());
        Candidate winner = null;
        Candidate runnerUp = null;
        for (Map.Entry<BigDecimal, Quantities> entry : levels.entrySet()) {
            Quantities level = entry.getValue();
            executableSells = Math.addExact(executableSells, level.sells);
            Candidate candidate = new Candidate(
                entry.getKey(), executableBuys, executableSells,
                Math.min(executableBuys, executableSells),
                Math.abs(executableBuys - executableSells)
            );
            candidates.add(candidate);
            if (winner == null || ranksAhead(candidate, winner, reference)) {
                runnerUp = winner;
                winner = candidate;
            } else if (runnerUp == null || ranksAhead(candidate, runnerUp, reference)) {
                runnerUp = candidate;
            }
            // Buys at this price remain eligible for this row, but not the next.
            executableBuys -= level.buys;
        }
        if (winner.matchedQuantity() == 0) {
            return new Decision(reference, null, Reason.NO_CROSS, candidates);
        }
        Reason reason = runnerUp == null ? Reason.ONLY_CANDIDATE
            : decidingRule(winner, runnerUp, reference);
        return new Decision(reference, winner.price(), reason, candidates);
    }

    private static boolean ranksAhead(Candidate first, Candidate second, BigDecimal reference) {
        Reason rule = decidingRule(first, second, reference);
        return rule != null && rule.compare(first, second, reference) > 0;
    }

    /** One priority order supplies both ranking and the reported winning rule. */
    private static Reason decidingRule(Candidate first, Candidate second, BigDecimal reference) {
        for (Reason rule : RANKING_RULES) {
            if (rule.compare(first, second, reference) != 0) return rule;
        }
        return null;
    }

    private static BigDecimal distance(Candidate candidate, BigDecimal reference) {
        return candidate.price().subtract(reference).abs();
    }

    private static final class Quantities {
        private long buys;
        private long sells;
    }

    public enum Reason {
        NO_LIMIT_PRICE,
        NO_CROSS,
        ONLY_CANDIDATE,
        MAX_VOLUME,
        MIN_IMBALANCE,
        NEAREST_REFERENCE,
        HIGHEST_PRICE;

        /** Positive means first wins under this criterion; zero leaves a tie. */
        private int compare(Candidate first, Candidate second, BigDecimal reference) {
            return switch (this) {
                case MAX_VOLUME -> Long.compare(first.matchedQuantity(), second.matchedQuantity());
                case MIN_IMBALANCE -> Long.compare(second.imbalance(), first.imbalance());
                case NEAREST_REFERENCE -> reference == null ? 0
                    : distance(second, reference).compareTo(distance(first, reference));
                case HIGHEST_PRICE -> first.price().compareTo(second.price());
                default -> 0;
            };
        }
    }

    public record Candidate(
        BigDecimal price,
        long buyQuantity,
        long sellQuantity,
        long matchedQuantity,
        long imbalance
    ) {
    }

    public record Decision(
        BigDecimal referencePrice,
        BigDecimal clearingPrice,
        Reason reason,
        List<Candidate> candidates
    ) {
        public Decision {
            candidates = List.copyOf(candidates);
        }
    }
}
