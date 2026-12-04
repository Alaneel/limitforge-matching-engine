package limitforge.core;

import java.math.BigDecimal;

/**
 * A range of prices with identical auction quantities. {@code low == null} means the range
 * extends to the smallest positive price; {@code high == null} means it is unbounded above.
 * Single prices have {@code low.equals(high)}.
 */
public record AuctionCandidate(
    BigDecimal low,
    BigDecimal high,
    long buyQty,
    long sellQty,
    long executable,
    long surplus,
    Side surplusSide
) {
    boolean isSinglePrice() {
        return low != null && high != null && low.compareTo(high) == 0;
    }

    String label() {
        if (isSinglePrice()) return low.toPlainString();
        String from = low == null ? "…" : low.toPlainString();
        String to = high == null ? "…" : high.toPlainString();
        return from + "–" + to;
    }
}
