package limitforge.core;

import java.math.BigDecimal;

/** Aggregated quantity at one price. */
public record BookLevel(BigDecimal price, long quantity, int orders) {
}
