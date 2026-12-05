package limitforge.core;

/** Why an accepted order stopped working before it was completely filled. */
public enum CancelReason {
    /** The owner asked for it. */
    REQUESTED,
    /** Immediate-or-cancel remainder. */
    IOC_REMAINDER,
    /** Fill-or-kill order that could not be filled completely on arrival. */
    FOK_UNFILLED,
    /** Immediate-or-cancel order with a minimum quantity that could not fill that much on arrival. */
    MIN_QTY_UNFILLED,
    /** Market order remainder with nothing left to trade against. */
    NO_LIQUIDITY,
    /**
     * Immediate-or-cancel remainder (or a whole fill-or-kill order) whose next execution would be
     * outside the instrument's price ranges. Unlike other orders it does not start a volatility
     * interruption.
     */
    OUTSIDE_PRICE_RANGE,
    /** Removed by self-trade prevention. */
    SELF_TRADE,
    /** Market or auction-only order that was not executed in its auction. */
    AUCTION_REMAINDER,
    /**
     * Post-only order still resting when a call phase began (an auction, a volatility interruption
     * or a halt): whatever trades there is not passive (T7 Xetra 5.3).
     */
    POST_ONLY_CALL_PHASE,
    /**
     * Midpoint peg still working when continuous trading stopped (an auction call, a volatility
     * interruption or a halt): pegging is only available during market hours (Nasdaq Rule 4703(d)).
     */
    PEG_OUTSIDE_CONTINUOUS,
    /** Immediate-or-cancel or fill-or-kill midpoint peg that arrived when one side of the book was empty. */
    NO_MIDPOINT,
    /**
     * Immediate-or-cancel or fill-or-kill sell marked short, while the short sale price test
     * applies, that could only have traded at or below the best bid; or a midpoint peg marked short
     * when the test started.
     */
    SHORT_SALE_PRICE_TEST,
    /**
     * Market order, immediate-or-cancel or fill-or-kill remainder whose next execution would be
     * outside a Limit Up-Limit Down price band.
     */
    PRICE_BAND,
    /**
     * Market order remainder that would have traded beyond its collar: further from the best contra
     * price at its arrival than the venue's market collar allows (Nasdaq Rule 4703(d), Cboe BZX 11.9(a)(2)).
     */
    MARKET_COLLAR,
    /** Day order (or other non-GTC order) still open when the market closed. */
    EXPIRED,
    /** The participant's credit limit was breached, and its settings cancel its orders then. */
    RISK_LIMIT,
    /** The kill switch was used on the participant, with its orders cancelled. */
    KILL_SWITCH,
    /** Cancelled by the venue operator. */
    ADMIN,
    /** Cancelled because the owner's session disconnected. */
    CANCEL_ON_DISCONNECT,
    /** The owner asked to cancel all its orders, or all in one instrument (FIX OrderMassCancelRequest). */
    MASS_CANCEL,
    /** A quote side withdrawn because the owner's market maker protection tripped in its instrument. */
    QUOTE_PROTECTION
}
