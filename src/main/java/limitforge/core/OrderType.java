package limitforge.core;

public enum OrderType {
    LIMIT, MARKET,
    /** Stop market: waits off the book until a trade reaches the stop price, then enters as a market order. */
    STOP,
    /** Stop limit: waits off the book until a trade reaches the stop price, then enters as a limit order. */
    STOP_LIMIT,
    /**
     * Midpoint peg (Nasdaq Rule 4703(d) Midpoint Pegging, managed form): never displayed, priced at
     * the midpoint of the quoted (round-lot) bid and offer (sub-penny if need be), or at its optional
     * limit price when that is less aggressive, and re-pegged with a new time priority whenever the
     * midpoint moves. Works only in continuous trading.
     */
    MIDPOINT_PEG;

    public boolean isStop() {
        return this == STOP || this == STOP_LIMIT;
    }

    /** Whether the order carries a limit price. */
    public boolean hasLimit() {
        return this == LIMIT || this == STOP_LIMIT;
    }
}
