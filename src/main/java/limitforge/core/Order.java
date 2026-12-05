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
    /** Quantity of busted trades: no longer filled, and not put back on the book either. */
    long bustedQty;
    /** Least quantity an immediate-or-cancel order must fill on arrival (0 for none). */
    long minQty;
    boolean postOnly;
    ShortSale shortSale;
    /** A short sale's own limit while the price test has re-priced it above the best bid; null otherwise. */
    BigDecimal ownLimit;
    /** A midpoint peg's optional limit price; null for none. Its {@link #price} is where it is pegged now. */
    BigDecimal pegLimit;
    /** A non-displayed limit order: never shown, ranked after displayed orders at its price. */
    boolean hidden;
    BigDecimal notional = BigDecimal.ZERO;
    long prioritySeq;
    OrderStatus status = OrderStatus.NEW;
    /**
     * Accepted but not in the book: an at-the-close order waiting for the closing call, or a
     * regular-hours order waiting out an extended-hours session.
     */
    boolean held;
    /** Eligible for the pre-market and post-market sessions (US extended hours). */
    boolean extendedHours;
    /** Iceberg peak size (FIX MaxFloor), or 0 for a fully visible order. */
    final long displayQty;
    /** What is left of the current iceberg peak. */
    long peak;
    /** The time of day a GTD order expires on its expire day; null at that day's close, or if not GTD. */
    final LocalTime expireAt;
    /** The trading day a GTD order expires on; 0 for other orders. */
    final int expireDay;
    /** Trigger price of a stop order; null otherwise. */
    BigDecimal stopPrice;
    /** A stop order that has not been triggered yet: off the book, invisible, not in auctions. */
    boolean waiting;
    /** The worst price a market order may trade at, set as it arrives (the venue's market collar); null for none. */
    BigDecimal collar;

    Order(long orderId, String participant, String clOrdId, String symbol, Side side, OrderType type,
          TimeInForce tif, BigDecimal price, long quantity, String stpGroup, StpMode stpMode,
          LocalTime acceptedAt, long prioritySeq, long displayQty, int expireDay, LocalTime expireAt, BigDecimal stopPrice) {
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
        this.displayQty = displayQty;
        this.expireAt = expireAt;
        this.expireDay = expireDay;
        this.stopPrice = stopPrice;
        this.waiting = type.isStop();
        showPeak();
    }

    boolean isIceberg() {
        return displayQty > 0;
    }

    boolean isPeg() {
        return type == OrderType.MIDPOINT_PEG;
    }

    /** Not shown to anyone: a midpoint peg or a hidden limit order. */
    boolean isHidden() {
        return hidden || isPeg();
    }

    /** Quantity other participants can see right now: none of a midpoint peg or a hidden order. */
    long displayed() {
        if (isHidden()) return 0;
        return isIceberg() ? Math.min(peak, leavesQty) : leavesQty;
    }

    /** Quantity continuous trading can reach right now: what is displayed, and all of a hidden order. */
    long reachable() {
        return isHidden() ? leavesQty : displayed();
    }

    /** Shows a fresh iceberg peak. */
    void showPeak() {
        peak = isIceberg() ? Math.min(displayQty, leavesQty) : 0;
    }

    boolean isMarket() {
        return type == OrderType.MARKET || type == OrderType.STOP;
    }

    boolean isWorking() {
        return !status.isDone();
    }

    void fill(long qty, BigDecimal tradePrice) {
        cumQty += qty;
        leavesQty -= qty;
        notional = notional.add(tradePrice.multiply(BigDecimal.valueOf(qty)));
        if (isIceberg()) peak = Math.max(0, peak - qty);
        status = leavesQty == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
    }

    /**
     * Takes a busted trade out of the order's executions. The quantity is not reinstated: leaves
     * stay as they are, and an order that is done stays done with its status.
     */
    void bust(long qty, BigDecimal tradePrice) {
        cumQty -= qty;
        bustedQty += qty;
        notional = notional.subtract(tradePrice.multiply(BigDecimal.valueOf(qty)));
        if (!status.isDone()) status = cumQty == 0 ? OrderStatus.NEW : OrderStatus.PARTIALLY_FILLED;
    }

    /** A trade of {@code qty} corrected from {@code oldPrice} to {@code newPrice}: only the average price changes. */
    void correct(long qty, BigDecimal oldPrice, BigDecimal newPrice) {
        notional = notional.add(newPrice.subtract(oldPrice).multiply(BigDecimal.valueOf(qty)));
    }

    /** Quantity that can no longer be worked: filled, or taken by a busted trade. */
    long usedQty() {
        return cumQty + bustedQty;
    }

    BigDecimal avgPrice(int priceScale) {
        if (cumQty == 0) return null;
        return notional.divide(BigDecimal.valueOf(cumQty), priceScale + 4, RoundingMode.HALF_EVEN).stripTrailingZeros();
    }

    OrderView view(int priceScale, long queueAhead) {
        return new OrderView(orderId, participant, clOrdId, List.copyOf(clOrdIds), symbol, side, type, tif,
            price, quantity, cumQty, leavesQty, avgPrice(priceScale), status, acceptedAt, queueAhead,
            isIceberg() ? displayQty : null, expireAt, stopPrice,
            type.isStop() ? !waiting : null, bustedQty, expireDay == 0 ? null : expireDay,
            minQty == 0 ? null : minQty, postOnly, shortSale, pegLimit, hidden, extendedHours, held);
    }
}
