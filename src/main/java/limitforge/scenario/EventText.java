package limitforge.scenario;

import java.math.BigDecimal;
import limitforge.core.Event;

/** One readable line per event, for terminals and failure reports. */
public final class EventText {
    private EventText() {
    }

    public static String line(Event event) {
        return String.format("%-8s #%-4d %s", Json.time(event.time()), event.seq(), describe(event));
    }

    public static String describe(Event event) {
        if (event instanceof Event.DayStarted e) {
            return "──── day " + e.day() + " ────";
        }
        if (event instanceof Event.MarketWideHalt e) {
            return marketHalt(e);
        }
        if (event instanceof Event.ParticipantBlocked e) {
            return e.participant() + " order entry blocked: " + (e.exposure() == null ? "kill switch"
                : "exposure " + e.exposure().toPlainString() + " is over the credit limit " + e.limit().toPlainString());
        }
        if (event instanceof Event.QuoteAcknowledged e) {
            StringBuilder text = new StringBuilder(e.participant() + " quote " + e.quoteId() + ":");
            for (limitforge.core.QuoteResult result : e.entries()) {
                text.append(' ').append(result.entryId()).append(' ').append(result.symbol())
                    .append(result.accepted() ? " accepted" : " rejected " + result.code() + " (" + result.text() + ")").append(';');
            }
            return text.substring(0, text.length() - 1);
        }
        if (event instanceof Event.ReplayFinished e) {
            StringBuilder text = new StringBuilder(e.symbol() + " replay finished: " + e.applied() + " of " + e.messages()
                + " messages applied");
            if (!e.skipped().isEmpty()) {
                text.append("; skipped");
                e.skipped().forEach((reason, count) -> text.append(' ').append(reason).append(' ').append(count).append(','));
                text.setLength(text.length() - 1);
            }
            if (e.clamped() > 0) text.append("; ").append(e.clamped()).append(" larger than what was left");
            return text.toString();
        }
        if (event instanceof Event.QuoteProtectionTriggered e) {
            return e.participant() + " market maker protection tripped in " + e.symbol() + ": " + e.limit()
                + "; quotes withdrawn until reset";
        }
        if (event instanceof Event.QuoteProtectionReset e) {
            return e.participant() + " market maker protection reset" + (e.tripped() ? "" : " (it had not tripped)");
        }
        if (event instanceof Event.ParticipantUnblocked e) {
            return e.participant() + " order entry unblocked";
        }
        if (event instanceof Event.PhaseChanged e) {
            return e.symbol() + " phase → " + e.phase();
        }
        if (event instanceof Event.OrderAccepted e) {
            return e.participant() + " " + e.clOrdId() + " accepted: " + side(e.side()) + " " + e.quantity() + " " + e.symbol()
                + " @ " + (e.orderType() == limitforge.core.OrderType.MIDPOINT_PEG ? pegged(e.price()) : price(e.price()))
                + (e.stopPrice() == null ? "" : " stop " + e.stopPrice().toPlainString())
                + " " + e.timeInForce();
        }
        if (event instanceof Event.OrderTriggered e) {
            return e.participant() + " " + e.clOrdId() + " triggered: stop " + e.stopPrice().toPlainString()
                + " reached by a trade at " + e.tradePrice().toPlainString();
        }
        if (event instanceof Event.OrderRejected e) {
            return e.participant() + " " + e.clOrdId() + " rejected " + e.code() + ": " + e.text();
        }
        if (event instanceof Event.Fill e) {
            return e.participant() + " " + e.clOrdId() + " filled " + e.quantity() + " @ " + price(e.price()) + " (" + e.liquidity()
                + ", cum " + e.cumQty() + ", leaves " + e.leavesQty() + ")";
        }
        if (event instanceof Event.OrderCancelled e) {
            return e.participant() + " " + e.origClOrdId() + " cancelled " + e.cancelledQty() + " (" + e.reason() + ")";
        }
        if (event instanceof Event.OrderReplaced e) {
            // No price and no stop price: a midpoint peg off the book (market orders cannot be amended).
            return e.participant() + " " + e.origClOrdId() + " → " + e.clOrdId() + " amended to " + e.quantity()
                + (e.price() == null && e.stopPrice() == null ? " (off the book: no midpoint)" : " @ " + price(e.price()))
                + (e.stopPrice() == null ? "" : " stop " + e.stopPrice().toPlainString())
                + (e.priorityKept() ? " (keeps priority)" : " (loses priority)");
        }
        if (event instanceof Event.PeakRefreshed e) {
            return e.participant() + " " + e.clOrdId() + " iceberg shows a new peak of " + e.displayed() + " @ " + price(e.price())
                + " (" + e.hidden() + " hidden, back of the queue)";
        }
        if (event instanceof Event.CancelRejected e) {
            return e.participant() + " " + e.responseTo().name().toLowerCase() + " of " + e.origClOrdId() + " rejected "
                + e.code() + ": " + e.text();
        }
        if (event instanceof Event.Trade e) {
            String how = e.auction() != null ? e.auction() + " auction" : side(e.aggressor()) + " aggressor";
            return "TRADE " + e.symbol() + " " + e.quantity() + " @ " + price(e.price()) + "  " + e.buyer() + " buys from "
                + e.seller() + " (" + how + ", trade " + e.tradeId() + ")";
        }
        if (event instanceof Event.TradeBusted e) {
            return "TRADE BUSTED " + e.symbol() + " trade " + e.tradeId() + ": " + e.quantity() + " @ " + price(e.price()) + "  "
                + e.buyer() + " no longer buys from " + e.seller();
        }
        if (event instanceof Event.FillBusted e) {
            return e.participant() + " " + e.clOrdId() + " fill of " + e.quantity() + " @ " + price(e.price()) + " busted (trade "
                + e.tradeId() + "; cum " + e.cumQty() + ", leaves " + e.leavesQty() + ", " + e.status() + ")";
        }
        if (event instanceof Event.TradeCorrected e) {
            return "TRADE CORRECTED " + e.symbol() + " trade " + e.tradeId() + ": " + e.quantity() + " @ " + price(e.oldPrice())
                + " → " + price(e.price()) + "  " + e.buyer() + " buys from " + e.seller();
        }
        if (event instanceof Event.FillCorrected e) {
            return e.participant() + " " + e.clOrdId() + " fill of " + e.quantity() + " @ " + price(e.oldPrice()) + " corrected to "
                + price(e.price()) + " (trade " + e.tradeId() + "; avg " + price(e.avgPrice()) + ")";
        }
        if (event instanceof Event.BookTop e) {
            return e.symbol() + " top " + (e.bidPrice() == null ? "—" : e.bidQty() + " @ " + price(e.bidPrice())) + " / "
                + (e.askPrice() == null ? "—" : e.askQty() + " @ " + price(e.askPrice()));
        }
        if (event instanceof Event.AuctionIndication e) {
            return e.symbol() + " " + e.auction() + " indicative " + price(e.price()) + ", paired " + e.pairedQty()
                + (e.surplusSide() == null ? ", no surplus" : ", surplus " + e.surplusQty() + " " + e.surplusSide());
        }
        if (event instanceof Event.VolatilityInterruption e) {
            return interruption(e);
        }
        if (event instanceof Event.ShortSaleRestricted e) {
            return e.symbol() + " short sale price test through day " + e.throughDay() + (e.price() == null ? " (operator)"
                : ": trade at " + price(e.price()) + " is 10% or more below the previous close " + price(e.previousClose()));
        }
        if (event instanceof Event.PriceBand e) {
            return e.symbol() + " price band " + price(e.lower()) + " – " + price(e.upper()) + " around " + price(e.reference());
        }
        if (event instanceof Event.LimitStateChanged e) {
            if (e.state() == limitforge.core.LimitState.NORMAL) return e.symbol() + " left the limit state";
            return e.symbol() + (e.state() == limitforge.core.LimitState.LIMIT_DOWN ? " limit down: best offer at the lower band "
                : " limit up: best bid at the upper band ") + price(e.band()) + "; trading pauses at " + Json.time(e.pauseAt())
                + " unless it leaves";
        }
        if (event instanceof Event.OrderRepriced e) {
            String what = e.participant() + " " + e.clOrdId() + " re-priced " + (e.oldPrice() == null ? "off the book" : price(e.oldPrice()));
            if (e.price() == null) return what + " → off the book (no midpoint)";
            return what + " → " + price(e.price()) + (e.limit() == null ? " (midpoint peg)" : " (own limit " + price(e.limit()) + ")");
        }
        if (event instanceof Event.AuctionCompleted e) {
            return e.symbol() + " " + e.auction() + " auction " + (e.price() == null ? "did not uncross"
                : "uncrossed at " + price(e.price()) + " for " + e.volume()) + " [" + e.rule() + "]";
        }
        return event.toString();
    }

    /** "XYZ volatility interruption: next price 51.50 outside the DYNAMIC range 49 – 51 around 50.00; call until 10:02:00". */
    static String interruption(Event.VolatilityInterruption e) {
        if ("LULD".equals(e.range())) {
            String collars = "; reopening collars " + e.lowerBound().toPlainString() + " – " + e.upperBound().toPlainString()
                + "; call until " + Json.time(e.endsAt());
            if (e.price().compareTo(e.referencePrice()) == 0) {
                return e.symbol() + " Limit Up-Limit Down trading pause: 15 seconds in a limit state at " + price(e.price()) + collars;
            }
            return e.symbol() + " trading pause extended: reopening price " + price(e.price()) + " is outside the collars" + collars;
        }
        String what = e.auction() == limitforge.core.AuctionType.VOLATILITY ? "volatility interruption"
            : "volatility interruption of the " + e.auction().name().toLowerCase() + " auction";
        String until = e.endsAt() == null ? "extended until resumed (the price is still outside the range)"
            : "call until " + Json.time(e.endsAt());
        return e.symbol() + " " + what + ": " + (e.endsAt() == null ? "price " : "next price ") + price(e.price())
            + " outside the " + e.range() + " range " + e.lowerBound().toPlainString() + " – "
            + e.upperBound().toPlainString() + " around " + e.referencePrice().toPlainString() + "; " + until;
    }

    /** "market-wide circuit breaker Level 1: SPX 4650.00 is 7% or more below the previous close 5000.00; all trading halts until 10:15:00". */
    static String marketHalt(Event.MarketWideHalt e) {
        String until = e.endsAt() == null ? "all trading halts for the rest of the day" : "all trading halts until " + Json.time(e.endsAt());
        String cause = e.price() == null ? " (operator)" : ": " + e.index() + " " + price(e.price()) + " is "
            + new int[] {7, 13, 20}[e.level() - 1] + "% or more below the previous close " + price(e.previousClose());
        return "market-wide circuit breaker Level " + e.level() + cause + "; " + until;
    }

    static String price(BigDecimal price) {
        return price == null ? "MKT" : price.toPlainString();
    }

    /** A midpoint peg's price as entered: "MID", or "MID limit 99.50". */
    static String pegged(BigDecimal limit) {
        return limit == null ? "MID" : "MID limit " + limit.toPlainString();
    }

    private static String side(Object side) {
        return side == null ? "" : side.toString().toLowerCase();
    }
}
