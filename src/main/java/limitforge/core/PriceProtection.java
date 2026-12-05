package limitforge.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Exchange-side price protection, as US listing markets have it: a collar that cancels the part of
 * a market order that would trade too far from the market, and a check that rejects limit orders
 * priced too far through it. On this single venue the national best bid and offer is the venue's
 * own displayed best bid and offer.
 *
 * <p>Nasdaq (Rule 4703(d) market collars, Rule 4757(c) limit order protection): a market order
 * does not trade more than the greater of $0.25 or 5% worse than the best bid or offer when it
 * arrives, and the rest is cancelled; a limit order priced more than the greater of $0.50 or 10%
 * through the best offer (bid) is rejected, in every session. Cboe BZX (Rule 11.9(a)(2)): the
 * market collar is the greater of $0.50 or 5%. NYSE (Rule 7.31(a)(2)(B), limit order price
 * protection): limit orders at or beyond the greater of $0.15 or 10%, 5% or 3% (by price) from
 * the best offer (bid) are rejected in regular hours, measured from the last trade or the previous
 * close when that side is empty; the percentage goes by that reference price.
 *
 * @param marketCollar    how far from the best contra price on arrival a market order may trade;
 *                        null for no collar
 * @param limitProtection how far through the best contra price a limit order may be priced; null for no check
 */
public record PriceProtection(Band marketCollar, Band limitProtection) {
    public static final PriceProtection NONE = new PriceProtection(null, null);

    public PriceProtection {
        if (marketCollar != null && (marketCollar.atThreshold() || marketCollar.lastSaleFallback() || marketCollar.regularHoursOnly())) {
            throw new IllegalArgumentException("a market collar takes only percent, minimum and tiered");
        }
    }

    /** Nasdaq: market collar $0.25 or 5%; limit order protection $0.50 or 10%, in every session. */
    public static final PriceProtection NASDAQ = new PriceProtection(
        new Band(new BigDecimal("5"), new BigDecimal("0.25"), false, false, false, false),
        new Band(new BigDecimal("10"), new BigDecimal("0.50"), false, false, false, false));

    /** NYSE: limit order price protection $0.15 or 10/5/3%, at the threshold, regular hours only. */
    public static final PriceProtection NYSE = new PriceProtection(null,
        new Band(null, new BigDecimal("0.15"), true, true, true, true));

    /** Cboe BZX: market collar $0.50 or 5%; limit price controls are optional user settings, so none. */
    public static final PriceProtection CBOE = new PriceProtection(
        new Band(new BigDecimal("5"), new BigDecimal("0.50"), false, false, false, false), null);

    /** Whether any protection is set. */
    public boolean any() {
        return marketCollar != null || limitProtection != null;
    }

    /**
     * A distance from a reference price: the greater of {@code percent} of it and {@code minimum}.
     *
     * @param percent          percent of the reference price; null with {@code tiered}
     * @param minimum          least distance, in price; zero for none
     * @param tiered           percent by the reference price, as for clearly erroneous trades: 10% up
     *                         to $25.00, 5% up to $50.00, 3% above
     * @param atThreshold      a price exactly at the distance is beyond it too (NYSE "at or above");
     *                         otherwise only a price further away is
     * @param lastSaleFallback with no best contra price, measure from the last trade, or the
     *                         reference price; otherwise no check then
     * @param regularHoursOnly only in regular trading hours, not in the extended-hours sessions
     */
    public record Band(BigDecimal percent, BigDecimal minimum, boolean tiered, boolean atThreshold,
                       boolean lastSaleFallback, boolean regularHoursOnly) {
        public Band {
            minimum = minimum == null ? BigDecimal.ZERO : minimum;
            if (tiered == (percent != null)) {
                throw new IllegalArgumentException("a price protection band needs either a percent or tiered, not both");
            }
            if (percent != null && (percent.signum() <= 0 || percent.compareTo(BigDecimal.valueOf(100)) >= 0)) {
                throw new IllegalArgumentException("a price protection percent must be above 0 and below 100, not " + percent);
            }
            if (minimum.signum() < 0) throw new IllegalArgumentException("a price protection minimum must not be negative");
        }

        public Band(BigDecimal percent, BigDecimal minimum) {
            this(percent, minimum, false, false, false, false);
        }

        /** The percent that applies at {@code price}. */
        public BigDecimal percentAt(BigDecimal price) {
            if (!tiered) return percent;
            if (price.compareTo(new BigDecimal("25.00")) <= 0) return BigDecimal.TEN;
            return price.compareTo(new BigDecimal("50.00")) <= 0 ? BigDecimal.valueOf(5) : BigDecimal.valueOf(3);
        }

        /** The distance from {@code reference}, with the percent tier taken at {@code tierPrice}. */
        public BigDecimal distance(BigDecimal reference, BigDecimal tierPrice) {
            Objects.requireNonNull(reference, "reference");
            BigDecimal share = reference.multiply(percentAt(tierPrice)).divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_EVEN);
            return share.max(minimum).stripTrailingZeros();
        }
    }
}
