package limitforge.core;

/**
 * Self-trade prevention, applied in continuous trading when the aggressor and a resting order
 * belong to the same STP group. The aggressor's mode decides, as on Binance and Coinbase.
 * Names follow Coinbase's newest/oldest wording: the taker is the newest order.
 */
public enum StpMode {
    /** Allow the self-trade. */
    NONE,
    /** Cancel the aggressor's remaining quantity; the resting order stays (Binance EXPIRE_TAKER, Coinbase cn). */
    CANCEL_TAKER,
    /** Cancel the resting order and keep matching (Binance EXPIRE_MAKER, Coinbase co). */
    CANCEL_MAKER,
    /** Cancel both (Binance EXPIRE_BOTH, Coinbase cb). */
    CANCEL_BOTH
}
