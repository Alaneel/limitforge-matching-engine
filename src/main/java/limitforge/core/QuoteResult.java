package limitforge.core;

/**
 * The outcome of one quote entry: accepted ({@code code} null) or rejected, with why. A rejected
 * entry leaves the participant no quote in that instrument on the sides the entry named.
 */
public record QuoteResult(String entryId, String symbol, RejectCode code, String text) {
    public boolean accepted() {
        return code == null;
    }
}
