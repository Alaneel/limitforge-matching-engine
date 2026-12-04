package limitforge.core;

public enum OrderType {
    LIMIT, MARKET,
    /** Stop market: waits off the book until a trade reaches the stop price, then enters as a market order. */
    STOP,
    /** Stop limit: waits off the book until a trade reaches the stop price, then enters as a limit order. */
    STOP_LIMIT;

    public boolean isStop() {
        return this == STOP || this == STOP_LIMIT;
    }

    /** Whether the order carries a limit price. */
    public boolean hasLimit() {
        return this == LIMIT || this == STOP_LIMIT;
    }
}
