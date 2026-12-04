package limitforge.core;

import java.math.BigDecimal;

/** Session statistics for one instrument; prices are null until there is a trade. */
public record InstrumentStats(
    String symbol,
    BigDecimal openPrice,
    BigDecimal closePrice,
    BigDecimal high,
    BigDecimal low,
    BigDecimal last,
    long volume,
    long trades,
    BigDecimal vwap
) {
}
