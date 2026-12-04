package limitforge.core;

import java.math.BigDecimal;

/**
 * An order entry request.
 *
 * @param price    required for limit orders, must be null for market orders
 * @param stpMode  overrides the participant's / venue's self-trade prevention mode; may be null
 * @param displayQty iceberg peak size (FIX MaxFloor), or 0 for a fully visible order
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
    long displayQty
) {
    public NewOrder {
        orderType = orderType == null ? (price == null ? OrderType.MARKET : OrderType.LIMIT) : orderType;
        timeInForce = timeInForce == null ? TimeInForce.DAY : timeInForce;
    }

    public NewOrder(String participant, String clOrdId, String symbol, Side side, OrderType orderType,
                    TimeInForce timeInForce, long quantity, BigDecimal price, StpMode stpMode) {
        this(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, 0);
    }

    public static NewOrder limit(String participant, String clOrdId, String symbol, Side side, long quantity, String price) {
        return new NewOrder(participant, clOrdId, symbol, side, OrderType.LIMIT, TimeInForce.DAY, quantity,
            new BigDecimal(price), null);
    }

    public static NewOrder market(String participant, String clOrdId, String symbol, Side side, long quantity) {
        return new NewOrder(participant, clOrdId, symbol, side, OrderType.MARKET, TimeInForce.DAY, quantity, null, null);
    }

    public NewOrder withTimeInForce(TimeInForce tif) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, tif, quantity, price, stpMode, displayQty);
    }

    public NewOrder withStpMode(StpMode mode) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, mode, displayQty);
    }

    /** An iceberg: only {@code peak} is displayed at a time. */
    public NewOrder withDisplayQty(long peak) {
        return new NewOrder(participant, clOrdId, symbol, side, orderType, timeInForce, quantity, price, stpMode, peak);
    }
}
