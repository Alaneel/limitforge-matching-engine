package limitforge.core;

public enum Phase {
    OPENING_CALL, CONTINUOUS, CLOSING_CALL, HALTED, VOLATILITY_INTERRUPTION, CLOSED,
    /** US extended hours: continuous trading before the open, for orders eligible for it. */
    PRE_MARKET,
    /** US extended hours: continuous trading after the closing auction, for orders eligible for it. */
    POST_MARKET;

    /** Orders accumulate without matching and an indicative auction price is published. */
    public boolean isCall() {
        return this == OPENING_CALL || this == CLOSING_CALL || this == HALTED || this == VOLATILITY_INTERRUPTION;
    }

    /** A pre-market or post-market session: continuous trading for extended-hours orders only. */
    public boolean isExtended() {
        return this == PRE_MARKET || this == POST_MARKET;
    }

    /** Orders match on arrival: continuous trading, or an extended-hours session. */
    public boolean isContinuous() {
        return this == CONTINUOUS || isExtended();
    }
}
