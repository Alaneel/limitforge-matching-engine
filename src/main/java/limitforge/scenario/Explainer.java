package limitforge.scenario;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import limitforge.core.AuctionType;
import limitforge.core.BookLevel;
import limitforge.core.Event;
import limitforge.core.OrderType;
import limitforge.core.OrderView;
import limitforge.core.Phase;
import limitforge.core.Side;
import limitforge.core.Venue;

/**
 * Answers "what happened to this order, and why is it (not) filled?" from the event log and the
 * venue's current state.
 */
public final class Explainer {
    private Explainer() {
    }

    public static List<String> explain(Venue venue, OrderView order) {
        List<String> lines = new ArrayList<>();
        String label = order.clOrdIds().get(0);
        long enteredQty = order.quantity();
        BigDecimal enteredPrice = order.price();
        long acceptedSeq = 0;
        for (Event event : venue.events()) {
            if (event instanceof Event.OrderAccepted e && e.orderId() == order.orderId()) {
                enteredQty = e.quantity();
                enteredPrice = e.price();
                acceptedSeq = e.seq();
                break;
            }
        }
        lines.add(label + ": " + order.side().name().toLowerCase() + " " + enteredQty + " " + order.symbol() + " @ "
            + (order.orderType() == OrderType.MIDPOINT_PEG ? EventText.pegged(enteredPrice) : EventText.price(enteredPrice)) + (order.stopPrice() == null ? "" : " stop " + order.stopPrice().toPlainString())
            + " " + order.timeInForce() + " by " + order.participant()
            + " (venue order " + order.orderId() + ")");
        Map<Long, Event.Trade> trades = new HashMap<>();
        boolean done = false;
        boolean waiting = order.stopPrice() != null; // a stop order is off the book until triggered
        int day = 1;
        Event.PriceBand band = null; // the Limit Up-Limit Down bands in effect, if any
        for (Event event : venue.events()) {
            if (event instanceof Event.PriceBand b && b.symbol().equals(order.symbol())) band = b;
            if (event instanceof Event.PhaseChanged p && p.symbol().equals(order.symbol()) && p.phase() != Phase.CONTINUOUS) band = null;
            // Several days: mark the day the order was entered and each day it lives into.
            if (event instanceof Event.DayStarted started) {
                day = started.day();
                if (started.seq() > acceptedSeq && acceptedSeq > 0 && !done) lines.add("  ──── day " + day + " ────");
            }
            if (event.seq() == acceptedSeq && venue.day() > 1) lines.add("  ──── day " + day + " ────");
            // After the order is done only a busted fill can still change it.
            if (done && !(event instanceof Event.FillBusted b && b.orderId() == order.orderId())
                && !(event instanceof Event.FillCorrected c && c.orderId() == order.orderId())) continue;
            if (event instanceof Event.Trade trade) trades.put(trade.tradeId(), trade);
            if (event instanceof Event.AuctionCompleted auction && auction.symbol().equals(order.symbol())
                && auction.seq() > acceptedSeq && !waiting) { // a waiting stop takes no part in auctions
                String note = auctionNote(order, auction, venue);
                if (note != null) lines.add("  " + Json.time(event.time()) + "  " + note);
            }
            if (event instanceof Event.VolatilityInterruption vi && vi.symbol().equals(order.symbol())
                && vi.seq() > acceptedSeq) {
                lines.add("  " + Json.time(event.time()) + "  " + EventText.interruption(vi));
            }
            if (event instanceof Event.MarketWideHalt halt && halt.seq() > acceptedSeq && !waiting) {
                lines.add("  " + Json.time(event.time()) + "  " + EventText.marketHalt(halt));
            }
            if (event instanceof Event.OrderTriggered t && t.orderId() == order.orderId()) waiting = false;
            String note = waiting && event instanceof Event.OrderReplaced r && r.orderId() == order.orderId()
                ? "amended (" + r.origClOrdId() + " → " + r.clOrdId() + ") to " + r.quantity()
                    + (r.price() == null ? "" : " @ " + r.price().toPlainString()) + ", stop " + r.stopPrice().toPlainString()
                    + ", while waiting off the book"
                // Nothing before the order existed is about it (a ClOrdID may have been used on an earlier day).
                : event.seq() < acceptedSeq ? null : describeFor(order, event, trades, day, band);
            if (note != null) lines.add("  " + Json.time(event.time()) + "  " + note);
            done = done || endsOrder(order, event);
        }
        lines.add("  now: " + order.status() + ", filled " + order.cumQty() + ", leaves " + order.leavesQty()
            + (order.avgPrice() == null ? "" : ", avg " + order.avgPrice().toPlainString())
            + (order.bustedQty() == 0 ? "" : ", busted " + order.bustedQty()));
        if (!order.status().isDone()) lines.addAll(whyResting(venue, order));
        return lines;
    }

    private static boolean endsOrder(OrderView order, Event event) {
        if (event instanceof Event.Fill e) return e.orderId() == order.orderId() && e.status().isDone();
        if (event instanceof Event.OrderCancelled e) return e.orderId() == order.orderId();
        if (event instanceof Event.OrderReplaced e) return e.orderId() == order.orderId() && e.status().isDone();
        return false;
    }

    private static String describeFor(OrderView order, Event event, Map<Long, Event.Trade> trades, int day,
                                      Event.PriceBand band) {
        if (event instanceof Event.OrderAccepted e && e.orderId() == order.orderId()) {
            String marks = (order.postOnly() ? ", post-only" : "")
                + (order.hidden() ? ", hidden (not displayed)" : "")
                + (order.orderType() == OrderType.MIDPOINT_PEG ? ", midpoint peg (not displayed"
                    + (order.pegLimit() == null ? "" : ", limit " + order.pegLimit().toPlainString()) + ")" : "")
                + (order.shortSale() == limitforge.core.ShortSale.SHORT ? ", marked short"
                    : order.shortSale() == limitforge.core.ShortSale.SHORT_EXEMPT ? ", marked short exempt" : "");
            return (order.displayQty() == null ? "accepted" : "accepted as an iceberg showing " + order.displayQty() + " at a time")
                + marks;
        }
        if (event instanceof Event.OrderRepriced e && e.orderId() == order.orderId() && order.orderType() == OrderType.MIDPOINT_PEG) {
            if (e.price() == null) {
                return "left the book: one side has no quote (no displayed round lot), so there is no midpoint; it comes back when both sides are quoted";
            }
            boolean atLimit = e.limit() != null && e.price().compareTo(e.limit()) == 0;
            return "re-pegged " + (e.oldPrice() == null ? "onto the book" : e.oldPrice().toPlainString()) + " → "
                + e.price().toPlainString() + (atLimit ? " (its limit: the midpoint is beyond it)" : " (the midpoint of the best bid and offer)")
                + "; a new price is a new place in the queue";
        }
        if (event instanceof Event.OrderRepriced e && e.orderId() == order.orderId()) {
            boolean atBand = band != null && e.price().compareTo(e.side() == Side.BUY ? band.upper() : band.lower()) == 0;
            if (e.price().compareTo(e.limit()) == 0) {
                return "re-priced back to its own limit " + e.price().toPlainString()
                    + " (neither a Limit Up-Limit Down band nor the short sale price test holds it any more)";
            }
            String why = atBand
                ? ": priced through the Limit Up-Limit Down " + (e.side() == Side.BUY ? "upper" : "lower")
                    + " band, it rests at the band, where it may trade"
                : ": under the short sale price test a short sale may not trade at or below the best bid, so it rests one tick above it";
            return "re-priced " + e.oldPrice().toPlainString() + " → " + e.price().toPlainString() + why + " (own limit "
                + e.limit().toPlainString() + "); a new price is a new place in the queue";
        }
        if (event instanceof Event.OrderTriggered e && e.orderId() == order.orderId()) {
            return "triggered: a trade at " + e.tradePrice().toPlainString() + " reached the stop price "
                + e.stopPrice().toPlainString() + "; entered the book as a new " + (order.price() == null ? "market" : "limit")
                + " order, at the back of the queue";
        }
        if (event instanceof Event.PeakRefreshed e && e.orderId() == order.orderId()) {
            return "peak used up; showed a new peak of " + e.displayed() + " (" + e.hidden()
                + " still hidden) and went to the back of the queue";
        }
        if (event instanceof Event.Fill e && e.orderId() == order.orderId()) {
            Event.Trade trade = trades.get(e.tradeId());
            String contra = trade == null ? "?" : order.side() == Side.BUY ? trade.seller() : trade.buyer();
            String how = switch (e.liquidity()) {
                case AUCTION -> "in the " + (trade == null ? "" : trade.auction().name().toLowerCase() + " ") + "auction";
                case MAKER -> "resting, hit by an incoming order";
                case TAKER -> "on arrival against the book";
            };
            return "filled " + e.quantity() + " @ " + e.price().toPlainString() + " against " + contra + " (" + how
                + "), leaves " + e.leavesQty();
        }
        if (event instanceof Event.FillBusted e && e.orderId() == order.orderId()) {
            return "fill of " + e.quantity() + " @ " + e.price().toPlainString() + " busted by the venue (trade " + e.tradeId()
                + "): filled now " + e.cumQty() + "; the quantity is not put back on the book, leaves " + e.leavesQty()
                + (e.status().isDone() ? ", the order stays " + e.status() : "");
        }
        if (event instanceof Event.FillCorrected e && e.orderId() == order.orderId()) {
            return "fill of " + e.quantity() + " @ " + e.oldPrice().toPlainString() + " corrected by the venue to "
                + e.price().toPlainString() + " (trade " + e.tradeId() + "): average price now " + e.avgPrice().toPlainString();
        }
        if (event instanceof Event.OrderReplaced e && e.orderId() == order.orderId()) {
            return "amended (" + e.origClOrdId() + " → " + e.clOrdId() + ") to " + e.quantity()
                + (e.price() == null ? " (off the book: no midpoint)" : " @ " + e.price().toPlainString())
                + (e.priorityKept() ? ", kept its place in the queue (quantity only went down)"
                    : ", went to the back of the queue (price changed or quantity went up)");
        }
        if (event instanceof Event.OrderCancelled e && e.orderId() == order.orderId()) {
            return "cancelled " + e.cancelledQty() + ": " + switch (e.reason()) {
                case REQUESTED -> "by its owner";
                case IOC_REMAINDER -> "immediate-or-cancel remainder";
                case FOK_UNFILLED -> "fill-or-kill could not be filled completely on arrival";
                case MIN_QTY_UNFILLED -> "immediate-or-cancel could not fill its minimum quantity on arrival";
                case NO_LIQUIDITY -> "market order ran out of liquidity";
                case OUTSIDE_PRICE_RANGE -> "its next execution would have been outside the price range"
                    + " (immediate-or-cancel and fill-or-kill orders do not start a volatility interruption)";
                case PRICE_BAND -> "its next execution would have been outside the Limit Up-Limit Down price band"
                    + " (market, immediate-or-cancel and fill-or-kill orders do not rest at the band)";
                case MARKET_COLLAR -> "market collar: its next execution would have been further from the best price"
                    + " when it arrived than the venue's collar allows, so the rest was cancelled";
                case RISK_LIMIT -> "its owner's credit limit was breached, and its risk settings cancel open orders then";
                case KILL_SWITCH -> "the kill switch was used on its owner, with open orders cancelled";
                case SELF_TRADE -> "self-trade prevention (it would have traded with its own firm)";
                case AUCTION_REMAINDER -> "only valid for the auction, which did not fill it";
                case SHORT_SALE_PRICE_TEST -> "short sale under the price test: it could only have traded at or below"
                    + " the best bid, which the test forbids (immediate-or-cancel orders are not re-priced)";
                case PEG_OUTSIDE_CONTINUOUS -> "midpoint pegs only work in continuous trading; it stopped"
                    + " (auction call, volatility interruption or halt)";
                case NO_MIDPOINT -> "immediate-or-cancel midpoint peg arrived with one side of the book empty: no midpoint to trade at";
                case POST_ONLY_CALL_PHASE -> "post-only orders leave the book when a call phase starts"
                    + " (auction, volatility interruption or halt): nothing traded there is passive";
                case EXPIRED -> order.timeInForce() != limitforge.core.TimeInForce.GTD ? "day order expired at the close"
                    : order.expireTime() == null ? "good till the end of day " + order.expireDay() + ", which has closed"
                    : order.expireDay() != null && order.expireDay() > day ? "its expire time " + Json.time(order.expireTime())
                        + " on day " + order.expireDay() + " is not after that day's start, so it expired when day " + day + " ended"
                    : e.time().isBefore(order.expireTime()) ? "its expire time " + Json.time(order.expireTime())
                        + " was after the close, so it expired when the day ended"
                    : "reached its expire time";
                case ADMIN -> "cancelled by the venue operator";
                case CANCEL_ON_DISCONNECT -> "owner's session disconnected";
                case MASS_CANCEL -> "owner's mass cancel request";
                case QUOTE_PROTECTION -> "market maker protection: its owner's quotes in this symbol filled more"
                    + " than its protection limits allow within the window, so the venue pulled them";
            };
        }
        if (event instanceof Event.CancelRejected e && e.participant().equals(order.participant())
            && order.clOrdIds().contains(e.origClOrdId())) {
            return e.responseTo().name().toLowerCase() + " request rejected: " + e.code() + " (" + e.text() + ")";
        }
        return null;
    }

    private static String auctionNote(OrderView order, Event.AuctionCompleted auction, Venue venue) {
        if (auction.price() == null) {
            return auction.auction().name().toLowerCase() + " auction did not uncross: " + auction.explanation();
        }
        boolean eligible = order.price() == null || (order.side() == Side.BUY
            ? order.price().compareTo(auction.price()) >= 0 : order.price().compareTo(auction.price()) <= 0);
        String head = auction.auction().name().toLowerCase() + " auction at " + auction.price().toPlainString() + " ("
            + auction.rule() + ")";
        if (!eligible) {
            return head + ": not executable, its limit " + order.price().toPlainString() + " is "
                + (order.side() == Side.BUY ? "below" : "above") + " the auction price";
        }
        boolean filledHere = false;
        // The auction's fills follow it at the same instant (times repeat on later days, so stop at the first other time).
        for (Event event : venue.eventsAfter(auction.seq())) {
            if (!event.time().equals(auction.time())) break;
            if (event instanceof Event.Fill fill && fill.orderId() == order.orderId()
                && fill.liquidity() == limitforge.core.Liquidity.AUCTION) {
                filledHere = true;
            }
        }
        if (!filledHere && auction.surplusSide() == order.side()) {
            return head + ": executable but unfilled — its side had a surplus of " + auction.surplusQty()
                + " and orders with better price or earlier time came first";
        }
        return filledHere ? head + ": " + auction.explanation() : null;
    }

    private static List<String> whyResting(Venue venue, OrderView order) {
        List<String> lines = new ArrayList<>();
        Phase phase = venue.phase(order.symbol());
        boolean closingReleased = phase == Phase.CLOSING_CALL || phase == Phase.CLOSED
            || (phase == Phase.VOLATILITY_INTERRUPTION && venue.interruptedAuction(order.symbol()) == AuctionType.CLOSING);
        if (Boolean.FALSE.equals(order.triggered())) {
            lines.add("  why: stop order waiting off the book for a trade at or " + (order.side() == Side.BUY ? "above " : "below ")
                + order.stopPrice().toPlainString());
        } else if (order.timeInForce().name().equals("AT_THE_CLOSE") && !closingReleased) {
            lines.add("  why: at-the-close orders wait, hidden, for the closing call (" + AuctionType.CLOSING + " auction)");
        } else if (order.held()) {
            // Before the open (pre-market, or closed before it) regular hours are later today.
            lines.add("  why: a regular-hours order, waiting off the book until " + (venue.now().isBefore(venue.schedule().open())
                ? "the opening auction" : "regular hours on the next trading day")
                + "; only orders eligible for extended hours trade in the pre-market and post-market sessions");
        } else if (order.orderType() == OrderType.MIDPOINT_PEG) {
            boolean atLimit = order.price() != null && order.pegLimit() != null && order.price().compareTo(order.pegLimit()) == 0;
            lines.add(order.price() == null
                ? "  why: midpoint peg waiting off the book: one side has no quote (no displayed round lot), so there is no midpoint"
                : "  why: midpoint peg resting, not displayed, at " + order.price().toPlainString()
                    + (atLimit ? " (its limit; the midpoint is beyond it)" : " (the midpoint of the best bid and offer)")
                    + "; incoming orders that reach it trade with it, and it moves with the midpoint");
        } else if (order.orderType().hasLimit() && order.leavesQty() > 0) {
            List<BookLevel> own = venue.depth(order.symbol(), order.side());
            long betterPriced = 0;
            for (BookLevel level : own) {
                boolean better = order.side() == Side.BUY ? level.price().compareTo(order.price()) > 0
                    : level.price().compareTo(order.price()) < 0;
                if (better) betterPriced += level.quantity();
            }
            List<BookLevel> contra = venue.depth(order.symbol(), order.side().opposite());
            String opposite = contra.isEmpty() ? "no " + (order.side() == Side.BUY ? "offers" : "bids")
                : "best " + (order.side() == Side.BUY ? "offer" : "bid") + " " + contra.get(0).price().toPlainString();
            lines.add("  why: resting " + (order.hidden() ? "hidden (not displayed, behind displayed orders at its price) " : "")
                + "at " + order.price().toPlainString() + " with " + order.queueAhead()
                + " displayed ahead at the same price and " + betterPriced + " at better prices; " + opposite + " (" + phase + ")");
            if (phase.isContinuous()) {
                String gap = contra.isEmpty() ? "the other side is empty"
                    : "the book is " + contra.get(0).price().subtract(order.price()).abs().toPlainString() + " away";
                lines.add("  needs: a " + (order.side() == Side.BUY ? "seller at " : "buyer at ")
                    + order.price().toPlainString() + (order.side() == Side.BUY ? " or lower" : " or higher")
                    + " (" + gap + ")");
            }
        }
        return lines;
    }
}
