package limitforge.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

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
 * @param tickTable      price-dependent tick sizes, or null for one tick at every price: each entry
 *                       is the lowest price of a band (the first is 0) and its tick, as in US Rule
 *                       612 (0.0001 below 1.00, 0.01 from 1.00) or the EU tick size regime. Each
 *                       band starts on its own tick and on the band below's, so the grid has no
 *                       gaps; {@code tickSize} is then the first band's tick.
 * @param luldTier       1 or 2 for US Limit Up-Limit Down price bands in continuous trading (the
 *                       LULD Plan's Tier 1 and Tier 2 NMS stocks), or null for none.
 * @param roundLot       the quote unit, a multiple of {@code lotSize} (0 means the lot size): orders
 *                       of any number of lots are accepted, but the quote (top of book, and the
 *                       best bid and offer that pegs, the short sale price test, Limit Up-Limit
 *                       Down and price protection go by) is at the least aggressive price at which
 *                       the displayed interest at and better than it adds up to a round lot, its
 *                       size rounded down to whole round lots (Reg NMS Rule 600(b)(93), Nasdaq
 *                       Rule 4756(c)(2), NYSE Rule 7.36(b)). Less than a round lot is an odd lot.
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
    Duration interruption,
    NavigableMap<BigDecimal, BigDecimal> tickTable,
    Integer luldTier,
    long roundLot
) {
    public Instrument {
        Objects.requireNonNull(symbol, "symbol");
        if (symbol.isBlank()) throw new IllegalArgumentException("symbol must not be blank");
        if (tickTable != null) {
            tickTable = checkedTable(symbol, tickTable);
            BigDecimal first = tickTable.firstEntry().getValue();
            if (tickSize != null && tickSize.compareTo(first) != 0) {
                throw new IllegalArgumentException(symbol + ": give either a tick or a tick table, not both");
            }
            tickSize = first;
        }
        tickSize = tickSize == null ? new BigDecimal("0.01") : tickSize;
        if (tickSize.signum() <= 0) throw new IllegalArgumentException(symbol + ": tickSize must be positive");
        if (lotSize <= 0) throw new IllegalArgumentException(symbol + ": lotSize must be positive");
        roundLot = roundLot == 0 ? lotSize : roundLot;
        if (roundLot < 0 || roundLot % lotSize != 0) {
            throw new IllegalArgumentException(symbol + ": the round lot must be a positive multiple of the lot size " + lotSize);
        }
        // It goes out in FIX Currency (15), so it must be a code a counterparty accepts.
        if (currency != null && !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException(symbol + ": currency '" + currency + "' must be a three-letter ISO 4217 code such as USD");
        }
        if (referencePrice != null) {
            if (referencePrice.signum() <= 0) {
                throw new IllegalArgumentException(symbol + ": referencePrice must be positive");
            }
            BigDecimal tick = tickAt(tickTable, tickSize, referencePrice);
            if (!isOnTick(referencePrice, tick)) {
                throw new IllegalArgumentException(symbol + ": referencePrice " + referencePrice.toPlainString()
                    + " is not a multiple of the tick " + tick.toPlainString() + " at that price");
            }
            referencePrice = referencePrice.setScale(scaleOf(tick));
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
        if (luldTier != null && luldTier != 1 && luldTier != 2) {
            throw new IllegalArgumentException(symbol + ": the LULD tier must be 1 or 2");
        }
        if (interruption != null && (interruption.isNegative() || interruption.isZero()
            || interruption.compareTo(Duration.ofHours(24)) >= 0)) {
            throw new IllegalArgumentException(symbol + ": interruption must be positive and shorter than a day");
        }
    }

    public Instrument(String symbol, BigDecimal tickSize, long lotSize, String currency, BigDecimal referencePrice,
                      BigDecimal collarPercent) {
        this(symbol, tickSize, lotSize, currency, referencePrice, collarPercent, null, null, null, null);
    }

    public Instrument(String symbol, BigDecimal tickSize, long lotSize, String currency, BigDecimal referencePrice,
                      BigDecimal collarPercent, BigDecimal dynamicRangePercent, BigDecimal staticRangePercent,
                      Duration interruption) {
        this(symbol, tickSize, lotSize, currency, referencePrice, collarPercent, dynamicRangePercent, staticRangePercent,
            interruption, null);
    }

    public Instrument(String symbol, BigDecimal tickSize, long lotSize, String currency, BigDecimal referencePrice,
                      BigDecimal collarPercent, BigDecimal dynamicRangePercent, BigDecimal staticRangePercent,
                      Duration interruption, NavigableMap<BigDecimal, BigDecimal> tickTable) {
        this(symbol, tickSize, lotSize, currency, referencePrice, collarPercent, dynamicRangePercent, staticRangePercent,
            interruption, tickTable, null);
    }

    public Instrument(String symbol, BigDecimal tickSize, long lotSize, String currency, BigDecimal referencePrice,
                      BigDecimal collarPercent, BigDecimal dynamicRangePercent, BigDecimal staticRangePercent,
                      Duration interruption, NavigableMap<BigDecimal, BigDecimal> tickTable, Integer luldTier) {
        this(symbol, tickSize, lotSize, currency, referencePrice, collarPercent, dynamicRangePercent, staticRangePercent,
            interruption, tickTable, luldTier, 0);
    }

    /**
     * The round lot Reg NMS Rule 600(b)(93) assigns at a price (the average closing price of the
     * evaluation period): 100 shares up to $250.00, 40 up to $1,000.00, 10 up to $10,000.00, 1 above;
     * 100 for a stock with no price yet.
     */
    public static long usRoundLot(BigDecimal price) {
        if (price == null || price.compareTo(new BigDecimal("250.00")) <= 0) return 100;
        if (price.compareTo(new BigDecimal("1000.00")) <= 0) return 40;
        return price.compareTo(new BigDecimal("10000.00")) <= 0 ? 10 : 1;
    }

    /** Less than a round lot. */
    public boolean isOddLot(long quantity) {
        return quantity < roundLot;
    }

    private static NavigableMap<BigDecimal, BigDecimal> checkedTable(String symbol, Map<BigDecimal, BigDecimal> table) {
        TreeMap<BigDecimal, BigDecimal> sorted = new TreeMap<>();
        for (Map.Entry<BigDecimal, BigDecimal> band : table.entrySet()) {
            BigDecimal from = band.getKey();
            BigDecimal tick = band.getValue();
            if (from == null || tick == null || from.signum() < 0 || tick.signum() <= 0) {
                throw new IllegalArgumentException(symbol + ": each tick band needs a price from 0 up and a positive tick");
            }
            // Stripped, so 1 and 1.00 are one band and equal tables are equal however they are written.
            if (sorted.put(from.stripTrailingZeros(), tick.stripTrailingZeros()) != null) {
                throw new IllegalArgumentException(symbol + ": two tick bands start at " + from.toPlainString());
            }
        }
        if (sorted.isEmpty() || sorted.firstKey().signum() != 0) {
            throw new IllegalArgumentException(symbol + ": the first tick band must start at 0");
        }
        BigDecimal below = null;
        for (Map.Entry<BigDecimal, BigDecimal> band : sorted.entrySet()) {
            BigDecimal from = band.getKey();
            if (from.signum() > 0 && (!isOnTick(from, band.getValue()) || !isOnTick(from, below))) {
                throw new IllegalArgumentException(symbol + ": the tick band from " + from.toPlainString()
                    + " must start on its own tick " + band.getValue().toPlainString() + " and on the band below's "
                    + below.toPlainString());
            }
            below = band.getValue();
        }
        return java.util.Collections.unmodifiableNavigableMap(sorted);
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
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, currency, new BigDecimal(price), collarPercent,
            dynamicRangePercent, staticRangePercent, interruption, tickTable, luldTier, roundLot);
    }

    public Instrument withCollarPercent(String percent) {
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, currency, referencePrice, new BigDecimal(percent),
            dynamicRangePercent, staticRangePercent, interruption, tickTable, luldTier, roundLot);
    }

    public Instrument withCurrency(String newCurrency) {
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, newCurrency, referencePrice, collarPercent,
            dynamicRangePercent, staticRangePercent, interruption, tickTable, luldTier, roundLot);
    }

    /** Volatility interruptions: dynamic and static price ranges in percent (either may be null) and call length. */
    public Instrument withPriceRanges(String dynamicPercent, String staticPercent, Duration length) {
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, currency, referencePrice, collarPercent,
            dynamicPercent == null ? null : new BigDecimal(dynamicPercent),
            staticPercent == null ? null : new BigDecimal(staticPercent), length, tickTable, luldTier, roundLot);
    }

    /** Price-dependent ticks: band start price → tick, the first band starting at 0. */
    public Instrument withTickTable(Map<BigDecimal, BigDecimal> table) {
        return new Instrument(symbol, null, lotSize, currency, referencePrice, collarPercent,
            dynamicRangePercent, staticRangePercent, interruption, checkedTable(symbol, table), luldTier, roundLot);
    }

    /** US Limit Up-Limit Down price bands, Tier 1 or 2; null for none. */
    public Instrument withLuld(Integer tier) {
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, currency, referencePrice, collarPercent,
            dynamicRangePercent, staticRangePercent, interruption, tickTable, tier, roundLot);
    }

    /** The quote unit: a round lot of this many shares (a multiple of the lot size). */
    public Instrument withRoundLot(long shares) {
        return new Instrument(symbol, tickTable == null ? tickSize : null, lotSize, currency, referencePrice, collarPercent,
            dynamicRangePercent, staticRangePercent, interruption, tickTable, luldTier, shares);
    }

    /** The most decimals any tick of the instrument has. */
    public int priceScale() {
        if (tickTable == null) return scaleOf(tickSize);
        int scale = 0;
        for (BigDecimal tick : tickTable.values()) scale = Math.max(scale, scaleOf(tick));
        return scale;
    }

    /** The tick at a price: the one of the band the price is in. */
    public BigDecimal tickAt(BigDecimal price) {
        return tickAt(tickTable, tickSize, price);
    }

    private static BigDecimal tickAt(NavigableMap<BigDecimal, BigDecimal> table, BigDecimal tick, BigDecimal price) {
        if (table == null || price.signum() < 0) return tick;
        return table.floorEntry(price).getValue();
    }

    public boolean isOnTick(BigDecimal price) {
        return isOnTick(price, tickAt(price));
    }

    /** Normalises a price that is already known to be on the tick grid, to its band's decimals. */
    public BigDecimal normalise(BigDecimal price) {
        return price.setScale(scaleOf(tickAt(price)));
    }

    /** The highest price on the tick grid at or below {@code price}. */
    public BigDecimal floorToTick(BigDecimal price) {
        BigDecimal tick = tickAt(price);
        return normalise(price.divide(tick, 0, RoundingMode.FLOOR).multiply(tick));
    }

    /** The lowest price on the tick grid at or above {@code price}. */
    public BigDecimal ceilToTick(BigDecimal price) {
        BigDecimal tick = tickAt(price);
        // Bands start on the tick of the band below, so this never passes the next band's start.
        return normalise(price.divide(tick, 0, RoundingMode.CEILING).multiply(tick));
    }

    /** The nearest price on the tick grid, halfway rounding up. */
    public BigDecimal roundToTick(BigDecimal price) {
        BigDecimal floor = floorToTick(price);
        BigDecimal ceil = ceilToTick(price);
        return price.subtract(floor).compareTo(ceil.subtract(price)) < 0 ? floor : ceil;
    }

    /** The next price on the tick grid above {@code price}. */
    public BigDecimal tickAbove(BigDecimal price) {
        BigDecimal ceil = ceilToTick(price);
        return ceil.compareTo(price) > 0 ? ceil : normalise(price.add(tickAt(price)));
    }

    /** The next price on the tick grid below {@code price} (zero or less below the first tick). */
    public BigDecimal tickBelow(BigDecimal price) {
        BigDecimal floor = floorToTick(price);
        if (floor.compareTo(price) < 0) return floor;
        // On a band's first price the step down is the band below's tick.
        Map.Entry<BigDecimal, BigDecimal> lower = tickTable == null ? null : tickTable.lowerEntry(price);
        BigDecimal tick = lower != null && tickTable.floorKey(price).compareTo(price) == 0 ? lower.getValue() : tickAt(price);
        BigDecimal below = price.subtract(tick);
        return below.signum() > 0 ? normalise(below) : below;
    }

    /** {@code ticks} steps along the tick grid from {@code price}: up if positive, down if negative. */
    public BigDecimal step(BigDecimal price, long ticks) {
        BigDecimal at = price;
        for (long i = 0; i < Math.abs(ticks); i++) at = ticks > 0 ? tickAbove(at) : tickBelow(at);
        return at;
    }

    /** The instrument's tick grid, for auction price determination. */
    public AuctionClearing.Grid grid() {
        return new AuctionClearing.Grid() {
            public BigDecimal above(BigDecimal price) {
                return tickAbove(price);
            }

            public BigDecimal below(BigDecimal price) {
                return tickBelow(price);
            }

            public BigDecimal nearest(BigDecimal price) {
                return roundToTick(price);
            }
        };
    }

    /** "0.01", or for a tick table "0.0001 from 0, 0.01 from 1" (band start and tick). */
    public String tickText() {
        if (tickTable == null) return tickSize.toPlainString();
        StringBuilder text = new StringBuilder();
        for (Map.Entry<BigDecimal, BigDecimal> band : tickTable.entrySet()) {
            if (text.length() > 0) text.append(", ");
            text.append(band.getValue().toPlainString()).append(" from ").append(band.getKey().toPlainString());
        }
        return text.toString();
    }

    /** The tick at a price, for messages: "0.01", or "0.01 at 1.50" when ticks depend on the price. */
    public String tickTextAt(BigDecimal price) {
        return tickTable == null ? tickSize.toPlainString() : tickAt(price).toPlainString() + " at " + price.toPlainString();
    }

    private static boolean isOnTick(BigDecimal price, BigDecimal tick) {
        return price.remainder(tick).signum() == 0;
    }

    private static int scaleOf(BigDecimal tick) {
        return Math.max(0, tick.stripTrailingZeros().scale());
    }
}
