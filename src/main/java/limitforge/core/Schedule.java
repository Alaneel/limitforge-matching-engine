package limitforge.core;

import java.time.LocalTime;
import java.util.Objects;

/**
 * One trading day. Before {@code open} the market is in the opening call; at {@code open} the
 * opening auction uncrosses and continuous trading starts; at {@code closingCall} the closing call
 * starts; at {@code close} the closing auction uncrosses and the market closes.
 */
public record Schedule(LocalTime open, LocalTime closingCall, LocalTime close) {
    public static final Schedule DEFAULT = new Schedule(
        LocalTime.of(9, 30), LocalTime.of(16, 0), LocalTime.of(16, 5));

    public Schedule {
        Objects.requireNonNull(open, "open");
        Objects.requireNonNull(closingCall, "closingCall");
        Objects.requireNonNull(close, "close");
        if (!open.isBefore(closingCall) || closingCall.isAfter(close)) {
            throw new IllegalArgumentException("schedule must satisfy open < closingCall <= close");
        }
    }

    public Phase phaseAt(LocalTime time) {
        if (time.isBefore(open)) return Phase.OPENING_CALL;
        if (time.isBefore(closingCall)) return Phase.CONTINUOUS;
        if (time.isBefore(close)) return Phase.CLOSING_CALL;
        return Phase.CLOSED;
    }
}
