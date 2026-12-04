package limitforge.core;

public enum Phase {
    OPENING_CALL, CONTINUOUS, CLOSING_CALL, HALTED, CLOSED;

    /** Orders accumulate without matching and an indicative auction price is published. */
    public boolean isCall() {
        return this == OPENING_CALL || this == CLOSING_CALL || this == HALTED;
    }
}
