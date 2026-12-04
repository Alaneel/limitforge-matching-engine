package limitforge.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/** Mutable working state of an accepted order. Owned by {@link Venue}; never shared outside it. */
final class Order {
    final long orderId;
    final String participant;
    final String symbol;
    final Side side;
    final OrderType type;
    final TimeInForce tif;
    final String stpGroup;
    final StpMode stpMode;
    final LocalTime acceptedAt;
    final List<String> clOrdIds = new ArrayList<>();
    String clOrdId;
    BigDecimal price;
    long quantity;
    long cumQty;
    long leavesQty;
    BigDecimal notional = BigDecimal.ZERO;
    long prioritySeq;
    OrderStatus status = OrderStatus.NEW;
    /** At-the-close order waiting for the closing call; not in the book. */
    boolean held;

    Order(long orderId, String participant, String clOrdId, String symbol, Side side, OrderType type,
          TimeInForce tif, BigDecimal price, long quantity, String stpGroup, StpMode stpMode,
          LocalTime acceptedAt, long prioritySeq) {
        this.orderId = orderId;
        this.participant = participant;
        this.clOrdId = clOrdId;
        this.clOrdIds.add(clOrdId);
        this.symbol = symbol;
        this.side = side;
        this.type = type;
        this.tif = tif;
        this.price = price;
        this.quantity = quantity;
        this.leavesQty = quantity;
        this.stpGroup = stpGroup;
        this.stpMode = stpMode;
        this.acceptedAt = acceptedAt;
        this.prioritySeq = prioritySeq;
    }

    boolean isMarket() {
        return type == OrderType.MARKET;
    }

    boolean isWorking() {
        return !status.isDone();
    }

    void fill(long qty, BigDecimal tradePrice) {
        cumQty += qty;
        leavesQty -= qty;
        notional = notional.add(tradePrice.multiply(BigDecimal.valueOf(qty)));
        status = leavesQty == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
    }

    BigDecimal avgPrice(int priceScale) {
        if (cumQty == 0) return null;
        return notional.divide(BigDecimal.valueOf(cumQty), priceScale + 4, RoundingMode.HALF_EVEN).stripTrailingZeros();
    }

    OrderView view(int priceScale, long queueAhead) {
        return new OrderView(orderId, participant, clOrdId, List.copyOf(clOrdIds), symbol, side, type, tif,
            price, quantity, cumQty, leavesQty, avgPrice(priceScale), status, acceptedAt, queueAhead);
    }
}
