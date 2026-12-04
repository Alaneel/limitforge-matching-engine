package limitforge.core;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * Seeded background order flow for one instrument, so the market moves while a test runs and
 * still produces the same events on every run.
 *
 * <p>Every {@code every} of virtual time, starting one interval after the venue's start time: the
 * mid price takes a random step of up to {@code volatilityTicks} ticks; the {@code maker} cancels
 * its orders and posts {@code levels} bids and asks around the mid, {@code spreadTicks} apart at the
 * top; and in continuous trading, with probability {@code takerProbability}, the {@code taker}
 * sends an IOC order that crosses the spread. Quantities are between {@code minLots} and
 * {@code maxLots} lots. Levels the price collar would reject are left out.
 *
 * @param mid starting mid price; {@code null} uses the instrument's reference price
 */
public record Flow(
    String symbol,
    Duration every,
    long seed,
    BigDecimal mid,
    int levels,
    int spreadTicks,
    int volatilityTicks,
    int minLots,
    int maxLots,
    double takerProbability,
    String maker,
    String taker
) {
    public Flow {
        Objects.requireNonNull(symbol, "symbol");
        every = every == null ? Duration.ofSeconds(5) : every;
        if (every.isZero() || every.isNegative() || every.compareTo(Duration.ofMillis(100)) < 0
            || every.compareTo(Duration.ofDays(1)) >= 0) {
            throw new IllegalArgumentException("flow " + symbol + ": 'every' must be at least 100 ms and less than a day");
        }
        if (levels < 1 || levels > 50) throw new IllegalArgumentException("flow " + symbol + ": levels must be 1–50");
        if (spreadTicks < 1) throw new IllegalArgumentException("flow " + symbol + ": spread must be at least 1 tick");
        if (volatilityTicks < 0) throw new IllegalArgumentException("flow " + symbol + ": volatility cannot be negative");
        if (minLots < 1 || maxLots < minLots) throw new IllegalArgumentException("flow " + symbol + ": need 1 ≤ min lots ≤ max lots");
        if (takerProbability < 0 || takerProbability > 1) {
            throw new IllegalArgumentException("flow " + symbol + ": takers must be a probability between 0 and 1");
        }
        maker = maker == null ? "FLOW-MM-" + symbol : maker;
        taker = taker == null ? "FLOW-TK-" + symbol : taker;
        if (maker.equals(taker)) throw new IllegalArgumentException("flow " + symbol + ": maker and taker must differ");
    }

    /** Defaults: every 5 s, 3 levels, 2-tick spread, 1-tick volatility, 1–10 lots, 30% takers. */
    public static Flow of(String symbol, long seed) {
        return new Flow(symbol, null, seed, null, 3, 2, 1, 1, 10, 0.3, null, null);
    }
}
