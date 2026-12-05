package limitforge.core;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.List;

/**
 * Everything the venue does is reported as an event with a gap-free sequence number and the
 * virtual time at which it happened. The same inputs always produce the same events.
 */
public sealed interface Event {
    long seq();

    LocalTime time();

    /** The symbol the event belongs to. */
    String symbol();

    /**
     * An iceberg order's peak was used up in continuous trading and a new one is shown. The order
     * goes to the back of the queue at its price.
     */
    record PeakRefreshed(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol, Side side,
        BigDecimal price, long displayed, long hidden
    ) implements Event {
    }

    /**
     * A new trading day started (day 1 is the first). Event times are times of day, so they start
     * again from the venue's start time. Belongs to no instrument: {@link #symbol()} is null.
     */
    /**
     * A market data replay has played its last message, or its day ended first: how many messages it
     * applied, and how many it skipped and why (for example {@code unknownOrder}: the order rested
     * before the file starts; {@code orderGone}: it was already filled or cancelled, perhaps by a
     * test's order). {@code clamped} counts cancellations and executions larger than what was left.
     */
    record ReplayFinished(long seq, LocalTime time, String symbol, int messages, long applied,
                          java.util.Map<String, Long> skipped, long clamped) implements Event {
        public ReplayFinished {
            skipped = java.util.Collections.unmodifiableMap(new java.util.TreeMap<>(skipped));
        }
    }

    record DayStarted(long seq, LocalTime time, int day) implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /**
     * The participant's order entry is blocked: new orders and replaces are rejected (cancels are
     * not) until it is unblocked. {@code reason} is CREDIT_LIMIT (its exposure went over its credit
     * limit; {@code exposure} and {@code limit} say by how much) or KILL_SWITCH (the operator, on the
     * participant's or its clearing firm's request). A participant blocked by the kill switch whose
     * exposure then goes over its credit limit is reported again, with reason CREDIT_LIMIT.
     */
    record ParticipantBlocked(
        long seq, LocalTime time, String participant, String reason, BigDecimal exposure, BigDecimal limit
    ) implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /**
     * The venue's answer to a mass quote: one result per entry, in the order sent. The quote sides
     * themselves are orders whose client order id is {@code <quoteId>:<entryId>:B} or {@code :S}; their
     * acceptance, replacement and withdrawal are summed up here rather than reported one by one.
     */
    record QuoteAcknowledged(long seq, LocalTime time, String participant, String quoteId, List<QuoteResult> entries)
        implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /** The participant's market maker protection tripped: its quotes in the instrument are withdrawn. */
    record QuoteProtectionTriggered(long seq, LocalTime time, String participant, String symbol, String limit)
        implements Event {
    }

    /** The participant reset its market maker protection ({@code tripped}: whether any had tripped). */
    record QuoteProtectionReset(long seq, LocalTime time, String participant, boolean tripped) implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /** The participant's order entry is open again. */
    record ParticipantUnblocked(long seq, LocalTime time, String participant) implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /**
     * A market-wide circuit breaker halted trading in every instrument (US MWCB, NYSE Rule 7.12):
     * Level 1 or 2 for 15 minutes, until {@code endsAt}; Level 3 for the rest of the day
     * ({@code endsAt} null). {@code price} is the index instrument's low that reached the level and
     * {@code previousClose} the close it declined from; both null when the operator halted the
     * market (as are they and {@code index} without a configured index). Belongs to no
     * instrument: {@link #symbol()} is null. The instruments' own phase changes follow.
     */
    record MarketWideHalt(
        long seq, LocalTime time, int level, String index, BigDecimal price, BigDecimal previousClose, LocalTime endsAt
    ) implements Event {
        @Override
        public String symbol() {
            return null;
        }
    }

    /** Phase of one instrument changed. */
    record PhaseChanged(long seq, LocalTime time, String symbol, Phase phase) implements Event {
    }

    record OrderAccepted(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol,
        Side side, OrderType orderType, TimeInForce timeInForce, BigDecimal price, long quantity, BigDecimal stopPrice
    ) implements Event {
    }

    /**
     * The short sale price test (US Regulation SHO Rule 201) applies to the symbol until the end of
     * trading day {@code throughDay}: triggered by a trade at {@code price}, at least 10% below the
     * previous close {@code previousClose}, or by the operator (both null).
     */
    record ShortSaleRestricted(
        long seq, LocalTime time, String symbol, BigDecimal price, BigDecimal previousClose, int throughDay
    ) implements Event {
    }

    /**
     * US Limit Up-Limit Down: the price bands continuous trading must stay within, around the
     * reference price {@code reference}. Sent when they are first set in a session phase and each
     * time they change. Trades outside them do not happen: orders priced through a band rest at it.
     */
    record PriceBand(
        long seq, LocalTime time, String symbol, BigDecimal reference, BigDecimal lower, BigDecimal upper
    ) implements Event {
    }

    /**
     * The quoted offer (the round-lot best offer) reached the lower band (LIMIT_DOWN) or the quoted
     * bid the upper band (LIMIT_UP), or the book left the band (NORMAL). Still in a limit state at
     * {@code pauseAt}, the symbol pauses for five minutes; null when NORMAL.
     */
    record LimitStateChanged(
        long seq, LocalTime time, String symbol, LimitState state, BigDecimal band, LocalTime pauseAt
    ) implements Event {
    }

    /**
     * The venue moved a resting order to another price: a short sale re-priced to one tick above
     * the best bid under the price test, an order priced through a Limit Up-Limit Down band re-priced
     * to it, or either back towards its own limit {@code limit}.
     */
    record OrderRepriced(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol, Side side,
        BigDecimal oldPrice, BigDecimal price, BigDecimal limit
    ) implements Event {
    }

    /**
     * A stop order's stop price was reached by a trade at {@code tradePrice}: it now enters the book
     * as an incoming market or limit order with a new time priority.
     */
    record OrderTriggered(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol, Side side,
        BigDecimal stopPrice, BigDecimal tradePrice
    ) implements Event {
    }

    record OrderRejected(
        long seq, LocalTime time, String participant, String clOrdId, String symbol, Side side,
        RejectCode code, String text
    ) implements Event {
    }

    /** One side of an execution, as reported to the order's owner. */
    record Fill(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol,
        Side side, long tradeId, BigDecimal price, long quantity, long cumQty, long leavesQty,
        BigDecimal avgPrice, Liquidity liquidity, OrderStatus status
    ) implements Event {
    }

    /**
     * An accepted order stopped working. For a requested cancel, {@code clOrdId} is the cancel
     * request's id and {@code origClOrdId} the id it replaced; for unsolicited cancels both are
     * the order's current id.
     */
    record OrderCancelled(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String origClOrdId,
        String symbol, Side side, long cancelledQty, long cumQty, CancelReason reason, OrderStatus status
    ) implements Event {
    }

    record OrderReplaced(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String origClOrdId,
        String symbol, Side side, BigDecimal price, long quantity, long cumQty, long leavesQty,
        boolean priorityKept, OrderStatus status, BigDecimal stopPrice
    ) implements Event {
    }

    /** A cancel or replace request was refused; the order (if any) is unchanged. */
    record CancelRejected(
        long seq, LocalTime time, String participant, String clOrdId, String origClOrdId, String symbol,
        RequestType responseTo, RejectCode code, OrderStatus orderStatus, String text
    ) implements Event {
    }

    /** Public trade report. {@code aggressor} is null for auction trades. */
    record Trade(
        long seq, LocalTime time, long tradeId, String symbol, BigDecimal price, long quantity,
        long buyOrderId, long sellOrderId, String buyer, String seller, Side aggressor, AuctionType auction
    ) implements Event {
    }

    /**
     * The venue cancelled a trade after the fact (a trade bust, as for an erroneous trade).
     * Positions and statistics no longer count it; see {@link FillBusted} for each side's order.
     */
    record TradeBusted(
        long seq, LocalTime time, long tradeId, String symbol, BigDecimal price, long quantity,
        long buyOrderId, long sellOrderId, String buyer, String seller
    ) implements Event {
    }

    /**
     * One side of a busted trade, as reported to the order's owner: {@code cumQty} and
     * {@code avgPrice} no longer include it. The quantity is not reinstated, so {@code leavesQty}
     * is unchanged and a done order keeps its status.
     */
    record FillBusted(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol,
        Side side, long tradeId, BigDecimal price, long quantity, long cumQty, long leavesQty,
        BigDecimal avgPrice, OrderStatus status
    ) implements Event {
    }

    /**
     * The venue corrected a trade's price after the fact (a trade price adjustment). The quantity
     * and positions are unchanged; statistics count the trade at its new price. See
     * {@link FillCorrected} for each side's order.
     */
    record TradeCorrected(
        long seq, LocalTime time, long tradeId, String symbol, BigDecimal oldPrice, BigDecimal price, long quantity,
        long buyOrderId, long sellOrderId, String buyer, String seller
    ) implements Event {
    }

    /**
     * One side of a corrected trade, as reported to the order's owner: {@code avgPrice} counts the
     * fill at its new price; quantities and status are unchanged.
     */
    record FillCorrected(
        long seq, LocalTime time, long orderId, String participant, String clOrdId, String symbol,
        Side side, long tradeId, BigDecimal oldPrice, BigDecimal price, long quantity, long cumQty, long leavesQty,
        BigDecimal avgPrice, OrderStatus status
    ) implements Event {
    }

    /** Best bid and offer after a change. Prices are null when a side is empty. */
    record BookTop(
        long seq, LocalTime time, String symbol, BigDecimal bidPrice, long bidQty,
        BigDecimal askPrice, long askQty
    ) implements Event {
    }

    /**
     * Published during call phases whenever the hypothetical auction outcome changes, like
     * Xetra's market imbalance information or Nasdaq's NOII. {@code price} is null when the book
     * is not crossed.
     */
    record AuctionIndication(
        long seq, LocalTime time, String symbol, AuctionType auction, BigDecimal price,
        long pairedQty, long surplusQty, Side surplusSide, BigDecimal referencePrice
    ) implements Event {
    }

    /**
     * Trading in the instrument is interrupted because the next price would leave a price range
     * (Xetra's volatility interruption). {@code auction} is the auction the interruption extends,
     * or VOLATILITY when continuous trading was interrupted. {@code price} is the potential price
     * that left the range and {@code range} which one (DYNAMIC around the last traded price, STATIC
     * around the last auction price). {@code endsAt} is null once the interruption is extended,
     * because its own price is still outside the static range: it then lasts until resumed.
     */
    record VolatilityInterruption(
        long seq, LocalTime time, String symbol, AuctionType auction, BigDecimal price, String range,
        BigDecimal referencePrice, BigDecimal lowerBound, BigDecimal upperBound, LocalTime endsAt
    ) implements Event {
    }

    /** Result of an uncrossing, including the evidence for the price. */
    record AuctionCompleted(
        long seq, LocalTime time, String symbol, AuctionType auction, BigDecimal price, long volume,
        long surplusQty, Side surplusSide, BigDecimal referencePrice, AuctionRule rule, String explanation,
        List<AuctionCandidate> candidates
    ) implements Event {
    }

    enum RequestType {
        CANCEL, REPLACE
    }
}
