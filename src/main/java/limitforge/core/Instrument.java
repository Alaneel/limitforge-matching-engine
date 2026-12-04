package limitforge.core;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;

/**
 * A tradable instrument.
 *
 * @param referencePrice previous close or another static reference; used by auctions and the
 *                       price collar until the first trade replaces it. May be {@code null}.
 * @param collarPercent  limit prices further than this many percent from the current reference
 *                       price are rejected. {@code null} disables the check.
 * @param dynamicRangePercent a trade further than this many percent from the last traded price
 *                       starts a volatility interruption instead (Xetra's dynamic price range).
 *                       {@code null} disables it.
 * @param staticRangePercent the same, around the last auction price of the day, or the reference
 *                       price before the first auction (Xetra's static price range). It is also
 *                       the corridor an interruption's own price must lie in, or the interruption
 *                       is extended until resumed by hand. {@code null} disables it.
 * @param interruption   length of a volatility interruption's call phase; defaults to two minutes.
 */
public record Instrument(
    String symbol,
    BigDecimal tickSize,
    long lotSize,
    String currency,
    BigDecimal referencePrice,
    BigDecimal collarPercent,
    BigDecimal dynamicRangePercent,
    BigDecimal staticRangePercent,
    Duration interruption
) {
    public Instrument {
        Objects.requireNonNull(symbol, "symbol");
        if (symbol.isBlank()) throw new IllegalArgumentException("symbol must not be blank");
        tickSize = tickSize == null ? new BigDecimal("0.01") : tickSize;
        if (tickSize.signum() <= 0) throw new IllegalArgumentException(symbol + ": tickSize must be positive");
        if (lotSize <= 0) throw new IllegalArgumentException(symbol + ": lotSize must be positive");
        // It goes out in FIX Currency (15), so it must be a code a counterparty accepts.
        if (currency != null && !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException(symbol + ": currency '" + currency + "' must be a three-letter ISO 4217 code such as USD");
        }
        if (referencePrice != null) {
            if (referencePrice.signum() <= 0) {
                throw new IllegalArgumentException(symbol + ": referencePrice must be positive");
            }
            if (!isOnTick(referencePrice, tickSize)) {
                throw new IllegalArgumentException(symbol + ": referencePrice " + referencePrice.toPlainString()
                    + " is not a multiple of tickSize " + tickSize.toPlainString());
            }
            referencePrice = referencePrice.setScale(scaleOf(tickSize));
        }
        if (collarPercent != null && collarPercent.signum() <= 0) {
            throw new IllegalArgumentException(symbol + ": collarPercent must be positive");
        }
        if (dynamicRangePercent != null && dynamicRangePercent.signum() <= 0) {
            throw new IllegalArgumentException(symbol + ": dynamicRangePercent must be positive");
        }
        if (staticRangePercent != null && staticRangePercent.signum() <= 0) {
            throw new IllegalArgumentException(symbol + ": staticRangePercent must be positive");
        }
        if (interruption != null && (interruption.isNegative() || interruption.isZero()
            || interruption.compareTo(Duration.ofHours(24)) >= 0)) {
            throw new IllegalArgumentException(symbol + ": interruption must be positive and shorter than a day");
        }
    }

    public Instrument(String symbol, BigDecimal tickSize, long lotSize, String currency, BigDecimal referencePrice,
                      BigDecimal collarPercent) {
        this(symbol, tickSize, lotSize, currency, referencePrice, collarPercent, null, null, null);
    }

    public static final Duration DEFAULT_INTERRUPTION = Duration.ofMinutes(2);

    /** The call phase length of a volatility interruption. */
    public Duration interruptionLength() {
        return interruption == null ? DEFAULT_INTERRUPTION : interruption;
    }

    public boolean hasPriceRanges() {
        return dynamicRangePercent != null || staticRangePercent != null;
    }

    public static Instrument of(String symbol, String tickSize, long lotSize) {
        return new Instrument(symbol, new BigDecimal(tickSize), lotSize, null, null, null);
    }

    public Instrument withReferencePrice(String price) {
        return new Instrument(symbol, tickSize, lotSize, currency, new BigDecimal(price), collarPercent,
            dynamicRangePercent, staticRangePercent, interruption);
    }

    public Instrument withCollarPercent(String percent) {
        return new Instrument(symbol, tickSize, lotSize, currency, referencePrice, new BigDecimal(percent),
            dynamicRangePercent, staticRangePercent, interruption);
    }

    public Instrument withCurrency(String newCurrency) {
        return new Instrument(symbol, tickSize, lotSize, newCurrency, referencePrice, collarPercent,
            dynamicRangePercent, staticRangePercent, interruption);
    }

    /** Volatility interruptions: dynamic and static price ranges in percent (either may be null) and call length. */
    public Instrument withPriceRanges(String dynamicPercent, String staticPercent, Duration length) {
        return new Instrument(symbol, tickSize, lotSize, currency, referencePrice, collarPercent,
            dynamicPercent == null ? null : new BigDecimal(dynamicPercent),
            staticPercent == null ? null : new BigDecimal(staticPercent), length);
    }

    public int priceScale() {
        return scaleOf(tickSize);
    }

    public boolean isOnTick(BigDecimal price) {
        return isOnTick(price, tickSize);
    }

    /** Normalises a price that is already known to be on the tick grid. */
    public BigDecimal normalise(BigDecimal price) {
        return price.setScale(priceScale());
    }

    private static boolean isOnTick(BigDecimal price, BigDecimal tick) {
        return price.remainder(tick).signum() == 0;
    }

    private static int scaleOf(BigDecimal tick) {
        return Math.max(0, tick.stripTrailingZeros().scale());
    }
}
