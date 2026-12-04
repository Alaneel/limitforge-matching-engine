package limitforge.core;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * A tradable instrument.
 *
 * @param referencePrice previous close or another static reference; used by auctions and the
 *                       price collar until the first trade replaces it. May be {@code null}.
 * @param collarPercent  limit prices further than this many percent from the current reference
 *                       price are rejected. {@code null} disables the check.
 */
public record Instrument(
    String symbol,
    BigDecimal tickSize,
    long lotSize,
    String currency,
    BigDecimal referencePrice,
    BigDecimal collarPercent
) {
    public Instrument {
        Objects.requireNonNull(symbol, "symbol");
        if (symbol.isBlank()) throw new IllegalArgumentException("symbol must not be blank");
        tickSize = tickSize == null ? new BigDecimal("0.01") : tickSize;
        if (tickSize.signum() <= 0) throw new IllegalArgumentException(symbol + ": tickSize must be positive");
        if (lotSize <= 0) throw new IllegalArgumentException(symbol + ": lotSize must be positive");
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
    }

    public static Instrument of(String symbol, String tickSize, long lotSize) {
        return new Instrument(symbol, new BigDecimal(tickSize), lotSize, null, null, null);
    }

    public Instrument withReferencePrice(String price) {
        return new Instrument(symbol, tickSize, lotSize, currency, new BigDecimal(price), collarPercent);
    }

    public Instrument withCollarPercent(String percent) {
        return new Instrument(symbol, tickSize, lotSize, currency, referencePrice, new BigDecimal(percent));
    }

    public Instrument withCurrency(String newCurrency) {
        return new Instrument(symbol, tickSize, lotSize, newCurrency, referencePrice, collarPercent);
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
