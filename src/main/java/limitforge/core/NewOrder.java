package limitforge.core;

import java.math.BigDecimal;

/**
 * An order entry request.
 *
 * @param price    required for limit orders, must be null for market orders
 * @param stpMode  overrides the participant's / venue's self-trade prevention mode; may be null
 * @param displayQty iceberg peak size (FIX MaxFloor), or 0 for a fully visible order
 * @param expireTime when a {@code GTD} order expires (virtual time of day); null for the end of its
 *                   expire day, or for orders that are not GTD
 * @param stopPrice  trigger price of a stop or stop limit order; null otherwise
 * @param expireDay  the trading day (1 = the first) on which a {@code GTD} order expires; null for today
 * @param minQty     the least quantity an immediate-or-cancel order must fill on arrival (FIX MinQty),
 *                   or 0 for none
 * @param postOnly   book-or-cancel (FIX ExecInst 6): a limit order that only rests, rejected if it
 *                   would trade on arrival
 * @param shortSale  a sell's short sale marking (FIX Side 5 or 6); null for a long sale or a buy
 * @param hidden     a non-displayed limit order: in the book at its price, never shown, ranked after
 *                   displayed orders at the same price
 * @param extendedHours eligible for the pre-market and post-market sessions (US extended hours);
 *                   otherwise the order works in regular trading hours only
 */
public record NewOrder(
    String participant,
    String clOrdId,
    String symbol,
    Side side,
    OrderType orderType,
    TimeInForce timeInForce,
    long quantity,
    BigDecimal price,
    StpMode stpMode,
    long displayQty,
    java.time.LocalTime expireTime,
    BigDecimal stopPrice,
    Integer expireDay,
    long minQty,
    boolean postOnly,
    ShortSale shortSale,
    boolean hidden,
    boolean extendedHours
) {
    public NewOrder {
        if (orderType == null) {
            orderType = stopPrice != null ? (price == null ? OrderType.STOP : OrderType.STOP_LIMIT)
                : price == null ? OrderType.MARKET : OrderType.LIMIT;
        }
        timeInForce = timeInForce == null ? TimeInForce.DAY : timeInForce;
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice, Integer expireDay, long minQty, boolean postOnly,
                    ShortSale shortSale, boolean hidden) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, expireDay, minQty, postOnly, shortSale, hidden, false);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice, Integer expireDay, long minQty, boolean postOnly,
                    ShortSale shortSale) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, expireDay, minQty, postOnly, shortSale, false);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice, Integer expireDay, long minQty) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, expireDay, minQty, false);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice, Integer expireDay, long minQty, boolean postOnly) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, expireDay, minQty, postOnly, null);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice, Integer expireDay) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, expireDay, 0);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime, BigDecimal stopPrice) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime,
            stopPrice, null);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty,
                    java.time.LocalTime expireTime) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime, null);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, 0);
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode, long displayQty) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, null);
    }

    public static NewOrder limit(String participant, String clOrdId, String symbol, Side side, long quantity, String price) {
        return new NewOrder(participant, clOrdId, symbol, side, OrderType.LIMIT, TimeInForce.DAY, quantity,
            new BigDecimal(price), null);
    }

    public static NewOrder market(String participant, String clOrdId, String symbol, Side side, long quantity) {
        return new NewOrder(participant, clOrdId, symbol, side, OrderType.MARKET, TimeInForce.DAY, quantity, null, null);
    }

    public NewOrder withTimeInForce(TimeInForce tif) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, tif, quantity, price, stpMode, displayQty, expireTime, stopPrice, expireDay, minQty, postOnly, shortSale, hidden, extendedHours);
    }

    public NewOrder withStpMode(StpMode mode) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, mode, displayQty, expireTime, stopPrice, expireDay, minQty, postOnly, shortSale, hidden, extendedHours);
    }

    /** Immediate-or-cancel with a minimum fill: cancelled unless at least {@code min} can trade on arrival. */
    public NewOrder withMinQty(long min) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime, stopPrice, expireDay, min, postOnly, shortSale, hidden, extendedHours);
    }

    /** Book-or-cancel: rests in the book, and is rejected if it would trade on arrival. */
    public NewOrder asPostOnly() {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime, stopPrice, expireDay, minQty, true, shortSale, hidden, extendedHours);
    }

    /** A sell marked short (or short exempt); null for a long sale. */
    public NewOrder withShortSale(ShortSale mark) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime, stopPrice, expireDay, minQty, postOnly, mark, hidden, extendedHours);
    }

    /** Not displayed at all: hidden liquidity at its price, behind displayed orders. */
    public NewOrder asHidden() {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty, expireTime, stopPrice, expireDay, minQty, postOnly, shortSale, true, extendedHours);
    }

    /** An iceberg: only {@code peak} is displayed at a time. */
    public NewOrder withDisplayQty(long peak) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, peak, expireTime, stopPrice, expireDay, minQty, postOnly, shortSale, hidden, extendedHours);
    }

    /** Good till date: expires at {@code time} today on the virtual clock. */
    public NewOrder goodTill(java.time.LocalTime time) {
        return goodTill(null, time);
    }

    /**
     * Good till date: expires on trading day {@code day} (null for today) at {@code time}, or at the
     * end of that day's session when {@code time} is null.
     */
    public NewOrder goodTill(Integer day, java.time.LocalTime time) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, TimeInForce.GTD, quantity, price, stpMode,
            displayQty, time, stopPrice, day, minQty, postOnly, shortSale, hidden, extendedHours);
    }

    /** A stop (no price) or stop limit order triggered at {@code stop}. */
    public NewOrder withStopPrice(String stop) {
        return new NewOrder(participant, clOrdId, symbol, side, price == null ? OrderType.STOP : OrderType.STOP_LIMIT,
            timeInForce, quantity, price, stpMode, displayQty, expireTime, new BigDecimal(stop), expireDay, minQty, postOnly, shortSale, hidden, extendedHours);
    }

    /** Eligible for the pre-market and post-market sessions, not only regular trading hours. */
    public NewOrder withExtendedHours() {
        return withExtendedHours(true);
    }

    /** Eligible for the pre-market and post-market sessions too ({@code true}), or regular trading hours only. */
    public NewOrder withExtendedHours(boolean eligible) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, displayQty,
            expireTime, stopPrice, expireDay, minQty, postOnly, shortSale, hidden, eligible);
    }
}
