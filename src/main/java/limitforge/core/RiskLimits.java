package limitforge.core;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * A participant's pre-trade risk settings, as US equity exchanges offer them to members (Nasdaq
 * Equity 6 Sections 3 and 5, Cboe BZX Rule 11.13 Interpretation .01, NYSE Rule 7.19).
 *
 * @param maxOrderNotional  largest notional value of one order: its limit price, or for an order
 *                          without one the last regular-hours trade (else the reference price),
 *                          times its quantity; null for no limit
 * @param creditLimit       daily gross credit limit: the notional of the participant's open orders
 *                          (booked price times leaves; none for orders without a price) plus
 *                          today's executions, buys and sells alike. An order that would take the
 *                          exposure over it is rejected; if the exposure goes over it anyway (an
 *                          execution of a market order, a re-priced order), order entry is blocked
 *                          until unblocked. Null for no limit.
 * @param cancelOnBreach    when the credit limit is breached, also cancel the participant's open
 *                          orders (except auction-only orders past their cancel cutoff)
 * @param maxDuplicates     most duplicates in a row accepted: an order with the same symbol, side,
 *                          order type, limit and stop prices and quantity as the participant's previous order on that side,
 *                          within {@code duplicateWindow} of it, is a duplicate; 0 for no check
 * @param duplicateWindow   how close a duplicate must follow the previous order; one second if not set
 * @param restrictedSymbols symbols the participant may not trade
 */
public record RiskLimits(BigDecimal maxOrderNotional, BigDecimal creditLimit, boolean cancelOnBreach,
                         int maxDuplicates, Duration duplicateWindow, Set<String> restrictedSymbols) {
    public static final RiskLimits NONE = new RiskLimits(null, null, false, 0, null, null);

    public RiskLimits {
        if (maxOrderNotional != null && maxOrderNotional.signum() <= 0) {
            throw new IllegalArgumentException("maxOrderNotional must be positive");
        }
        if (creditLimit != null && creditLimit.signum() <= 0) throw new IllegalArgumentException("creditLimit must be positive");
        if (maxDuplicates < 0) throw new IllegalArgumentException("maxDuplicates must not be negative");
        duplicateWindow = duplicateWindow == null ? Duration.ofSeconds(1) : duplicateWindow;
        if (duplicateWindow.isNegative() || duplicateWindow.isZero()) {
            throw new IllegalArgumentException("duplicateWindow must be positive");
        }
        // Sorted, so that written scenarios and reports list them in the same order every run.
        restrictedSymbols = restrictedSymbols == null ? Collections.emptySortedSet()
            : Collections.unmodifiableSortedSet(new TreeSet<>(restrictedSymbols));
    }

    /** Whether any setting is made. */
    public boolean any() {
        return maxOrderNotional != null || creditLimit != null || maxDuplicates > 0 || !restrictedSymbols.isEmpty();
    }
}
