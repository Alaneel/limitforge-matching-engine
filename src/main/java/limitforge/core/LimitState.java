package limitforge.core;

/** Limit Up-Limit Down state of a symbol in continuous trading. */
public enum LimitState {
    /** Neither quote is at its band. */
    NORMAL,
    /** The quoted bid (the round-lot best bid) is at the upper band. */
    LIMIT_UP,
    /** The quoted offer is at the lower band. */
    LIMIT_DOWN
}
