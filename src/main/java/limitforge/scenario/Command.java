package limitforge.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.List;
import limitforge.core.CancelReason;
import limitforge.core.NewOrder;
import limitforge.core.Side;

/** One action in a scenario. Times are carried by {@link Step}. */
public sealed interface Command {
    record Submit(NewOrder order) implements Command {
    }

    /** @param as the cancel request's own client order id, or null */
    record Cancel(String participant, String clOrdId, String as) implements Command {
    }

    record Amend(String participant, String clOrdId, String as, Long quantity, BigDecimal price, BigDecimal stopPrice)
        implements Command {
        public Amend(String participant, String clOrdId, String as, Long quantity, BigDecimal price) {
            this(participant, clOrdId, as, quantity, price, null);
        }

    }

    record Halt(String symbol) implements Command {
    }

    record Resume(String symbol) implements Command {
    }

    /** The operator starts the short sale price test for the symbol: today and the next trading day. */
    record RestrictShortSales(String symbol) implements Command {
    }

    /** The operator halts the whole market as a market-wide circuit breaker of this level (1, 2 or 3) would. */
    record MarketWideHalt(int level) implements Command {
    }

    /** Ends the trading day (through the close) and starts the next one. */
    record NextDay() implements Command {
    }

    /** Venue-initiated cancel of a trade, by its trade id. */
    record Bust(long tradeId) implements Command {
    }

    /** Venue-initiated correction of a trade's price, by its trade id. */
    record Correct(long tradeId, BigDecimal price) implements Command {
    }

    record FailNext(String participant, int count, String text) implements Command {
    }

    /**
     * @param reason ADMIN unless replaying a session disconnect or a mass cancel
     * @param symbol only this instrument, or null for all
     * @param side only this side, or null for both
     */
    record CancelAll(String participant, CancelReason reason, String symbol, Side side) implements Command {
        public CancelAll {
            reason = reason == null ? CancelReason.ADMIN : reason;
        }

        public CancelAll(String participant, CancelReason reason) {
            this(participant, reason, null, null);
        }
    }

    /**
     * A mass quote: the participant's quotes in each entry's instrument, set side by side. With
     * {@code reset}, the participant's tripped market maker protection is lifted first.
     */
    record Quote(String participant, String quoteId, List<limitforge.core.QuoteEntry> entries, boolean reset) implements Command {
        public Quote {
            entries = List.copyOf(entries);
        }

        public Quote(String participant, String quoteId, List<limitforge.core.QuoteEntry> entries) {
            this(participant, quoteId, entries, false);
        }
    }

    /** Withdraws the participant's quotes in the given instruments, or all of them if none are given. */
    record CancelQuotes(String participant, List<String> symbols, CancelReason reason) implements Command {
        public CancelQuotes {
            symbols = List.copyOf(symbols);
            reason = reason == null ? CancelReason.MASS_CANCEL : reason;
        }
    }

    /** The kill switch: blocks the participant's order entry, and with {@code cancel} cancels its orders. */
    record Block(String participant, boolean cancel) implements Command {
    }

    /** Lifts a block on the participant's order entry. */
    record Unblock(String participant) implements Command {
    }

    /** Assertions about the venue at this point; see {@link Expectations}. */
    record Expect(JsonNode spec) implements Command {
    }
}
