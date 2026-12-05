package limitforge.core;

import java.math.BigDecimal;

/**
 * One instrument's two-sided (or one-sided) quote in a mass quote. A side is named when its price
 * or size is given; a side not named leaves the participant's quote on that side as it is. Size 0
 * withdraws that side's quote.
 *
 * @param entryId the client's id for this entry (FIX QuoteEntryID), echoed in the acknowledgement
 * @param bidSize the new open bid quantity, or null to leave the bid alone (if the price is null too)
 */
public record QuoteEntry(String symbol, String entryId, BigDecimal bidPrice, Long bidSize, BigDecimal offerPrice,
                         Long offerSize) {
    public boolean namesBid() {
        return bidPrice != null || bidSize != null;
    }

    public boolean namesOffer() {
        return offerPrice != null || offerSize != null;
    }
}
