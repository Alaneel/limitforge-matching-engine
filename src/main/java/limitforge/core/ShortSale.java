package limitforge.core;

/**
 * How a sell order is marked under US Regulation SHO (FIX Side 5 and 6). An unmarked sell is a
 * long sale.
 */
public enum ShortSale {
    /** Sell short (FIX Side 5): subject to the short sale price test while it applies. */
    SHORT,
    /** Sell short exempt (FIX Side 6): marked by the broker as exempt from the price test. */
    SHORT_EXEMPT
}
