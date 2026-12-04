package limitforge.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Auction price determination following the Deutsche Börse Xetra market model
 * (T7 Release 14.1, section 11.1.1):
 *
 * <ol>
 *   <li>the price with the highest executable volume;</li>
 *   <li>then the lowest surplus;</li>
 *   <li>if the surplus is on the buy side at every remaining price, the highest price; if it is on
 *       the sell side everywhere, the lowest price;</li>
 *   <li>otherwise (surplus on both sides, or none) the reference price decides: the auction price
 *       is the reference price, limited to the range of remaining prices.</li>
 * </ol>
 *
 * Every price on the tick grid is a candidate, not only order limits: quantities are constant
 * between limits, so the book is evaluated as ranges of prices. Market orders make a range
 * unbounded; the reference price then picks a price inside it (Xetra examples 2b, 3b and 6).
 * Pure function: it never changes orders.
 */
public final class AuctionClearing {
    private AuctionClearing() {
    }

    /** A limit order's remaining quantity at its price, or a market order's ({@code price == null}). */
    public record Interest(BigDecimal price, long quantity) {
    }

    public record Result(
        BigDecimal price,
        long volume,
        long surplus,
        Side surplusSide,
        AuctionRule rule,
        String explanation,
        List<AuctionCandidate> candidates
    ) {
    }

    /** The prices an auction may clear at: a fixed tick, or ticks that depend on the price. */
    public interface Grid {
        /** The next price on the grid above {@code price}. */
        BigDecimal above(BigDecimal price);

        /** The next price on the grid below {@code price}; zero or less below the first one. */
        BigDecimal below(BigDecimal price);

        /** The nearest price on the grid, halfway rounding up. */
        BigDecimal nearest(BigDecimal price);

        static Grid of(BigDecimal tick) {
            return new Grid() {
                public BigDecimal above(BigDecimal price) {
                    return price.divide(tick, 0, RoundingMode.FLOOR).add(BigDecimal.ONE).multiply(tick);
                }

                public BigDecimal below(BigDecimal price) {
                    return price.divide(tick, 0, RoundingMode.CEILING).subtract(BigDecimal.ONE).multiply(tick);
                }

                public BigDecimal nearest(BigDecimal price) {
                    return price.divide(tick, 0, RoundingMode.HALF_UP).multiply(tick);
                }
            };
        }
    }

    public static Result determine(
        List<Interest> buys, List<Interest> sells, BigDecimal reference, BigDecimal tick
    ) {
        return determine(buys, sells, reference, Grid.of(tick));
    }

    public static Result determine(
        List<Interest> buys, List<Interest> sells, BigDecimal reference, Grid tick
    ) {
        // A midpoint execution can leave the last price between ticks; an auction price cannot be.
        if (reference != null && tick.nearest(reference).compareTo(reference) != 0) {
            reference = tick.nearest(reference);
        }
        long marketBuys = 0;
        long marketSells = 0;
        TreeMap<BigDecimal, long[]> levels = new TreeMap<>(); // [buyQty, sellQty] at each limit
        for (Interest buy : buys) {
            if (buy.price() == null) marketBuys = Math.addExact(marketBuys, buy.quantity());
            else levels.computeIfAbsent(buy.price(), p -> new long[2])[0] += buy.quantity();
        }
        for (Interest sell : sells) {
            if (sell.price() == null) marketSells = Math.addExact(marketSells, sell.quantity());
            else levels.computeIfAbsent(sell.price(), p -> new long[2])[1] += sell.quantity();
        }
        List<AuctionCandidate> candidates = candidates(levels, marketBuys, marketSells, tick);

        long maxVolume = 0;
        for (AuctionCandidate candidate : candidates) maxVolume = Math.max(maxVolume, candidate.executable());
        if (maxVolume == 0) {
            return new Result(null, 0, 0, null, AuctionRule.NO_CROSS,
                "No buy and sell interest overlaps, so nothing can execute.", candidates);
        }
        List<AuctionCandidate> best = new ArrayList<>();
        for (AuctionCandidate candidate : candidates) {
            if (candidate.executable() == maxVolume) best.add(candidate);
        }
        boolean uniqueByVolume = best.size() == 1 && best.get(0).isSinglePrice();
        long minSurplus = Long.MAX_VALUE;
        for (AuctionCandidate candidate : best) minSurplus = Math.min(minSurplus, candidate.surplus());
        final long surplusFloor = minSurplus;
        best.removeIf(candidate -> candidate.surplus() != surplusFloor);
        String volumeText = "Maximum executable volume is " + maxVolume;

        if (best.size() == 1 && best.get(0).isSinglePrice()) {
            AuctionCandidate winner = best.get(0);
            AuctionRule rule = uniqueByVolume ? AuctionRule.MAX_VOLUME : AuctionRule.MIN_SURPLUS;
            String text = uniqueByVolume
                ? volumeText + ", reached only at " + winner.low().toPlainString() + "."
                : volumeText + "; " + winner.low().toPlainString() + " is the only such price with the lowest surplus ("
                    + winner.surplus() + ").";
            return result(winner.low(), winner, rule, text, candidates);
        }

        String range = describe(best);
        boolean allBuySurplus = best.stream().allMatch(c -> c.surplusSide() == Side.BUY);
        boolean allSellSurplus = best.stream().allMatch(c -> c.surplusSide() == Side.SELL);
        String prefix = volumeText + " with surplus " + minSurplus + " at " + range + ". ";

        if (allBuySurplus || allSellSurplus) {
            boolean buySide = allBuySurplus;
            BigDecimal lowest = lowest(best);
            BigDecimal highest = highest(best);
            BigDecimal preferred = buySide ? highest : lowest;
            String sideText = "The surplus is on the " + (buySide ? "buy" : "sell") + " side at every one of these prices, so the "
                + (buySide ? "highest" : "lowest") + " price wins";
            if (preferred != null) {
                return result(preferred, find(best, preferred), AuctionRule.SURPLUS_SIDE,
                    prefix + sideText + ": " + preferred.toPlainString() + ".", candidates);
            }
            // Unbounded because of market orders: the reference price picks a price in the range.
            if (reference != null) {
                BigDecimal price = clip(reference, lowest, highest);
                return result(price, find(best, price), AuctionRule.REFERENCE_PRICE,
                    prefix + sideText + ", but market orders leave the range open, so the reference price "
                        + reference.toPlainString() + " limited to the range decides: " + price.toPlainString() + ".",
                    candidates);
            }
            BigDecimal fallback = buySide ? lowest : highest;
            if (fallback == null) {
                return new Result(null, 0, 0, null, AuctionRule.NO_REFERENCE,
                    prefix + "Only market orders can execute and there is no reference price.", candidates);
            }
            return result(fallback, find(best, fallback), AuctionRule.NO_REFERENCE,
                prefix + sideText + ", but market orders leave the range open and there is no reference price; "
                    + "LimitForge uses the bounded end of the range: " + fallback.toPlainString() + ".", candidates);
        }

        BigDecimal low;
        BigDecimal high;
        String situation;
        if (minSurplus > 0) {
            // Surplus on both sides: between the highest buy-surplus price and the lowest sell-surplus price.
            low = null;
            high = null;
            for (AuctionCandidate candidate : best) {
                if (candidate.surplusSide() == Side.BUY) low = max(low, candidate.high() == null ? candidate.low() : candidate.high());
                if (candidate.surplusSide() == Side.SELL) high = min(high, candidate.low() == null ? candidate.high() : candidate.low());
            }
            situation = "The surplus is on the buy side at some prices and on the sell side at others, so the range is "
                + rangeText(low, high) + " and the reference price decides";
        } else {
            low = lowest(best);
            high = highest(best);
            situation = "There is no surplus at any of these prices, so the reference price decides within "
                + rangeText(low, high);
        }
        if (reference == null) {
            BigDecimal fallback = low != null ? low : high;
            if (fallback == null) {
                return new Result(null, 0, 0, null, AuctionRule.NO_REFERENCE,
                    prefix + situation + ", but there is no reference price.", candidates);
            }
            return result(fallback, find(best, fallback), AuctionRule.NO_REFERENCE,
                prefix + situation + ", but there is no reference price; LimitForge uses the lowest price in the range: "
                    + fallback.toPlainString() + ".", candidates);
        }
        BigDecimal price = clip(reference, low, high);
        return result(price, find(best, price), AuctionRule.REFERENCE_PRICE,
            prefix + situation + ": reference " + reference.toPlainString() + " gives " + price.toPlainString() + ".",
            candidates);
    }

    private static Result result(
        BigDecimal price, AuctionCandidate at, AuctionRule rule, String text, List<AuctionCandidate> candidates
    ) {
        return new Result(price, at.executable(), at.surplus(), at.surplusSide(), rule, text, candidates);
    }

    private static List<AuctionCandidate> candidates(
        TreeMap<BigDecimal, long[]> levels, long marketBuys, long marketSells, Grid tick
    ) {
        List<AuctionCandidate> out = new ArrayList<>();
        if (levels.isEmpty()) {
            out.add(candidate(null, null, marketBuys, marketSells));
            return out;
        }
        long totalLimitBuys = 0;
        long totalLimitSells = 0;
        for (long[] quantities : levels.values()) {
            totalLimitBuys += quantities[0];
            totalLimitSells += quantities[1];
        }
        List<Map.Entry<BigDecimal, long[]>> entries = new ArrayList<>(levels.entrySet());
        BigDecimal first = entries.get(0).getKey();
        if (tick.below(first).signum() > 0) {
            out.add(candidate(null, tick.below(first), marketBuys + totalLimitBuys, marketSells));
        }
        long buysAtOrAbove = totalLimitBuys;
        long sellsAtOrBelow = 0;
        for (int i = 0; i < entries.size(); i++) {
            BigDecimal price = entries.get(i).getKey();
            long[] quantities = entries.get(i).getValue();
            sellsAtOrBelow += quantities[1];
            out.add(candidate(price, price, marketBuys + buysAtOrAbove, marketSells + sellsAtOrBelow));
            buysAtOrAbove -= quantities[0];
            if (i + 1 < entries.size()) {
                BigDecimal gapLow = tick.above(price);
                BigDecimal gapHigh = tick.below(entries.get(i + 1).getKey());
                if (gapLow.compareTo(gapHigh) <= 0) {
                    out.add(candidate(gapLow, gapHigh, marketBuys + buysAtOrAbove, marketSells + sellsAtOrBelow));
                }
            }
        }
        BigDecimal last = entries.get(entries.size() - 1).getKey();
        out.add(candidate(tick.above(last), null, marketBuys, marketSells + totalLimitSells));
        return out;
    }

    private static AuctionCandidate candidate(BigDecimal low, BigDecimal high, long buys, long sells) {
        long executable = Math.min(buys, sells);
        long surplus = Math.abs(buys - sells);
        Side side = buys > sells ? Side.BUY : sells > buys ? Side.SELL : null;
        return new AuctionCandidate(low, high, buys, sells, executable, surplus, side);
    }

    private static AuctionCandidate find(List<AuctionCandidate> candidates, BigDecimal price) {
        for (AuctionCandidate candidate : candidates) {
            boolean aboveLow = candidate.low() == null || price.compareTo(candidate.low()) >= 0;
            boolean belowHigh = candidate.high() == null || price.compareTo(candidate.high()) <= 0;
            if (aboveLow && belowHigh) return candidate;
        }
        throw new IllegalStateException("price " + price + " is outside the remaining candidates");
    }

    /** Lowest bounded price of the ranges, or null if a range is unbounded below. */
    private static BigDecimal lowest(List<AuctionCandidate> candidates) {
        BigDecimal lowest = null;
        for (AuctionCandidate candidate : candidates) {
            if (candidate.low() == null) return null;
            lowest = min(lowest, candidate.low());
        }
        return lowest;
    }

    /** Highest bounded price of the ranges, or null if a range is unbounded above. */
    private static BigDecimal highest(List<AuctionCandidate> candidates) {
        BigDecimal highest = null;
        for (AuctionCandidate candidate : candidates) {
            if (candidate.high() == null) return null;
            highest = max(highest, candidate.high());
        }
        return highest;
    }

    private static BigDecimal clip(BigDecimal value, BigDecimal low, BigDecimal high) {
        if (low != null && value.compareTo(low) < 0) return low;
        if (high != null && value.compareTo(high) > 0) return high;
        return value;
    }

    private static BigDecimal min(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static BigDecimal max(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static String rangeText(BigDecimal low, BigDecimal high) {
        return (low == null ? "…" : low.toPlainString()) + "–" + (high == null ? "…" : high.toPlainString());
    }

    private static String describe(List<AuctionCandidate> candidates) {
        StringBuilder text = new StringBuilder();
        for (AuctionCandidate candidate : candidates) {
            if (!text.isEmpty()) text.append(", ");
            text.append(candidate.label());
        }
        return text.toString();
    }
}
