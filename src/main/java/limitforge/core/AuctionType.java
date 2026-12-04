package limitforge.core;

public enum AuctionType {
    OPENING, CLOSING, REOPENING,
    /** The price determination ending a volatility interruption triggered in continuous trading. */
    VOLATILITY
}
