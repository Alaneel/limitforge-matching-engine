package limitforge.core;

/** Why an order, cancel or replace request was refused. */
public enum RejectCode {
    UNKNOWN_PARTICIPANT,
    UNKNOWN_SYMBOL,
    MISSING_CLORDID,
    DUPLICATE_CLORDID,
    INVALID_SIDE,
    INVALID_QUANTITY,
    INVALID_PRICE,
    INVALID_TICK,
    CURRENCY_NOT_PERMITTED,
    EXCEEDS_MAX_QUANTITY,
    PRICE_OUTSIDE_COLLAR,
    INSUFFICIENT_POSITION,
    MARKET_CLOSED,
    TIF_NOT_ALLOWED_IN_PHASE,
    UNKNOWN_ORDER,
    TOO_LATE,
    NOT_REPLACEABLE,
    INVALID_DISPLAY_QTY,
    INVALID_MIN_QTY,
    INVALID_POST_ONLY,
    /** A post-only order (new, or amended to a new price) that would trade on arrival. */
    WOULD_TAKE_LIQUIDITY,
    /** A market sell marked short while the short sale price test applies. */
    SHORT_SALE_PRICE_TEST,
    INVALID_EXPIRE_TIME,
    THROTTLED,
    INVALID_STOP_PRICE,
    INVALID_TIME_IN_FORCE,
    /** A limit order priced too far through the best contra price (limit order price protection). */
    PRICE_PROTECTION,
    INJECTED
}
