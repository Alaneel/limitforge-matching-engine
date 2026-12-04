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
    LocalTime expireTime
) {
}
