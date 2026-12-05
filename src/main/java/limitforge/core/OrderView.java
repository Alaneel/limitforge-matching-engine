package limitforge.core;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.List;

/**
 * Read-only snapshot of an order.
 *
 * @param clOrdIds   every client order id the order has had (original first)
 * @param queueAhead quantity resting ahead of this order at its own price (time priority);
 *                   0 for orders that are not resting in the book; counts only displayed quantity
 * @param displayQty iceberg peak size, or null for a fully visible order
 * @param expireTime when a GTD order expires, or null
 * @param stopPrice  a stop order's trigger price, or null
 * @param triggered  for stop orders, whether a trade has reached the stop price; null otherwise
 * @param bustedQty  quantity of the order's busted trades (taken out of cumQty, not reinstated)
 * @param expireDay  the trading day on which a GTD order expires (at expireTime, or at that day's
 *                   close when expireTime is null), or null
 * @param minQty     an immediate-or-cancel order's minimum quantity, or null
 * @param postOnly   whether it is a book-or-cancel order
 * @param shortSale  a sell's short sale marking, or null for a long sale or a buy
 * @param pegLimit   a midpoint peg's limit price, or null; its {@code price} is where it is pegged
 *                   now, null while one side of the book is empty
 * @param hidden     whether it is a non-displayed limit order
 * @param extendedHours whether it is eligible for extended hours (otherwise regular hours only)
 * @param held       accepted but off the book for now: an at-the-close order before the closing
 *                   call, or a regular-hours order during an extended-hours session
 */
public record OrderView(
    long orderId,
    String participant,
    String clOrdId,
    List<String> clOrdIds,
    String symbol,
    Side side,
    OrderType orderType,
    TimeInForce timeInForce,
    BigDecimal price,
    long quantity,
    long cumQty,
    long leavesQty,
    BigDecimal avgPrice,
    OrderStatus status,
    LocalTime acceptedAt,
    long queueAhead,
    Long displayQty,
    LocalTime expireTime,
    BigDecimal stopPrice,
    Boolean triggered,
    long bustedQty,
    Integer expireDay,
    Long minQty,
    boolean postOnly,
    ShortSale shortSale,
    BigDecimal pegLimit,
    boolean hidden,
    boolean extendedHours,
    boolean held
) {
}
