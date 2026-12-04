package limitforge.core;

/** The step of the price-determination procedure that settled the auction price. */
public enum AuctionRule {
    /** Nothing is executable, so there is no auction price. */
    NO_CROSS,
    /** Several prices remain and there is no reference price to choose between them. */
    NO_REFERENCE,
    /** Exactly one price maximises the executable volume. */
    MAX_VOLUME,
    /** Several prices maximise volume; exactly one minimises the surplus. */
    MIN_SURPLUS,
    /** The surplus is on the same side at every remaining price: highest price for a buy surplus, lowest for a sell surplus. */
    SURPLUS_SIDE,
    /** The reference price, limited to the range of remaining prices, decides. */
    REFERENCE_PRICE
}
