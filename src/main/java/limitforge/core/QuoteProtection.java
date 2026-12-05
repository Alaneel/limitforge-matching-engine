package limitforge.core;

import java.time.Duration;

/**
 * Market maker protection: limits on how much of a participant's quotes in one instrument can trade
 * within a time window. Fills are counted over the {@code window} up to the latest one (Eurex T7
 * 5.6; Cboe's rate-based limits, Nasdaq's "Rapid Fire" and CME's Mass Quote Protection work the same
 * way). When a count goes over its limit, the participant's quotes in that instrument are withdrawn
 * and new quotes there are refused until the participant resets the protection. Auction fills and
 * fills against the participant's own orders do not count. A limit of 0 is not checked.
 *
 * @param window  how far back from the latest fill fills count
 * @param volume  most quantity the quotes may trade within the window
 * @param fills   most quote fills within the window
 * @param percent most "percentage of quote" within the window: for each fill, its quantity as a
 *                percentage of the size quoted on that side (rounded), added up (T7)
 */
public record QuoteProtection(Duration window, long volume, int fills, int percent) {
    public QuoteProtection {
        if (window == null || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("quote protection window must be positive");
        }
        if (volume < 0 || fills < 0 || percent < 0) throw new IllegalArgumentException("quote protection limits must not be negative");
        if (volume == 0 && fills == 0 && percent == 0) {
            throw new IllegalArgumentException("quote protection needs a volume, fills or percent limit");
        }
    }
}
