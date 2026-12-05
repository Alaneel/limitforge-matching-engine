package limitforge.core;

import java.math.BigDecimal;

/**
 * One displayed resting order, as an order-by-order (market-by-order) feed shows it: its venue order
 * id, price, displayed quantity and time priority. A lower priority is earlier in the queue; it
 * changes whenever the order loses its place (a price change, a size increase, a fresh iceberg peak).
 */
public record BookOrder(long orderId, BigDecimal price, long quantity, long priority) {
}
