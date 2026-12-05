package limitforge.core;

import java.time.LocalTime;
import java.util.Objects;

/**
 * One trading day. Before {@code open} the market is in the opening call; at {@code open} the
 * opening auction uncrosses and continuous trading starts; at {@code closingCall} the closing call
 * starts; at {@code close} the closing auction uncrosses and the market closes.
 *
 * <p>With US extended hours, {@code preMarket} starts a pre-market session of continuous trading
 * that takes the opening call's place (before it the market is closed), and {@code postMarket}
 * ends a post-market session that follows the closing auction. Either may be null: no session.
 */
public record Schedule(LocalTime open, LocalTime closingCall, LocalTime close, LocalTime preMarket, LocalTime postMarket) {
    public static final Schedule DEFAULT = new Schedule(
        LocalTime.of(9, 30), LocalTime.of(16, 0), LocalTime.of(16, 5));

    public Schedule(LocalTime open, LocalTime closingCall, LocalTime close) {
        this(open, closingCall, close, null, null);
    }

    public Schedule {
        Objects.requireNonNull(open, "open");
        Objects.requireNonNull(closingCall, "closingCall");
        Objects.requireNonNull(close, "close");
        if (!open.isBefore(closingCall) || closingCall.isAfter(close)) {
            throw new IllegalArgumentException("schedule must satisfy open < closingCall <= close");
        }
        if (preMarket != null && !preMarket.isBefore(open)) {
            throw new IllegalArgumentException("the pre-market session must start before the open " + open);
        }
        if (postMarket != null && !postMarket.isAfter(close)) {
            throw new IllegalArgumentException("the post-market session must end after the close " + close);
        }
    }

    public Phase phaseAt(LocalTime time) {
        if (time.isBefore(open)) {
            if (preMarket == null) return Phase.OPENING_CALL;
            return time.isBefore(preMarket) ? Phase.CLOSED : Phase.PRE_MARKET;
        }
        if (time.isBefore(closingCall)) return Phase.CONTINUOUS;
        if (time.isBefore(close)) return Phase.CLOSING_CALL;
        if (postMarket != null && time.isBefore(postMarket)) return Phase.POST_MARKET;
        return Phase.CLOSED;
    }

    /** Whether there is an extended-hours session (pre-market or post-market). */
    public boolean hasExtendedHours() {
        return preMarket != null || postMarket != null;
    }
}
