package limitforge.core;

import java.time.Duration;
import java.time.LocalTime;

/**
 * Order entry and cancel cutoffs for auction-only orders, as US listing markets have them: from
 * a set time before the opening or closing auction, new market-on-open/close or limit-on-open/close
 * orders are rejected, and requests to cancel or replace them are refused. Each value is how long
 * before the auction (the schedule's open or close, so an early close moves the cutoffs with it);
 * null for no cutoff.
 *
 * <p>For example NYSE (Rule 7.35B): every closing cutoff 10 minutes before the close. Nasdaq
 * (Rule 4702): market-on-close entry 5 minutes, limit-on-close 2 minutes, cancels 10 minutes
 * before; market- and limit-on-open entry 2 minutes, cancels 5 minutes before the open.
 *
 * @param marketOnOpen  no new market-on-open orders from this long before the open
 * @param limitOnOpen   no new limit-on-open orders from this long before the open
 * @param cancelOnOpen  at-the-open orders cannot be cancelled or replaced from this long before the open
 * @param marketOnClose no new market-on-close orders from this long before the close
 * @param limitOnClose  no new limit-on-close orders from this long before the close
 * @param cancelOnClose at-the-close orders cannot be cancelled or replaced from this long before the close
 */
public record AuctionCutoffs(
    Duration marketOnOpen,
    Duration limitOnOpen,
    Duration cancelOnOpen,
    Duration marketOnClose,
    Duration limitOnClose,
    Duration cancelOnClose
) {
    public static final AuctionCutoffs NONE = new AuctionCutoffs(null, null, null, null, null, null);

    public AuctionCutoffs {
        for (Duration value : new Duration[] {marketOnOpen, limitOnOpen, cancelOnOpen, marketOnClose, limitOnClose, cancelOnClose}) {
            if (value != null && (value.isNegative() || value.toHours() >= 24)) {
                throw new IllegalArgumentException("an auction cutoff must be from 0 up to a day before the auction, not " + value);
            }
        }
    }

    /** Whether any cutoff is set. */
    public boolean any() {
        return !equals(NONE);
    }

    /**
     * The time of day from which a cutoff {@code before} the auction at {@code auction} applies;
     * null for no cutoff. One that would fall before midnight is at midnight.
     */
    public static LocalTime at(Duration before, LocalTime auction) {
        if (before == null) return null;
        long nanos = auction.toNanoOfDay() - before.toNanos();
        return nanos <= 0 ? LocalTime.MIDNIGHT : LocalTime.ofNanoOfDay(nanos);
    }
}
