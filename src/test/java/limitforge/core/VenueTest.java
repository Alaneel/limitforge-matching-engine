package limitforge.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class VenueTest {
    private static final String SYM = "SIA";

    private static Venue venue(Participant... participants) {
        VenueConfig.Builder builder = VenueConfig.builder()
            .instrument(new Instrument(SYM, new BigDecimal("0.01"), 100, "SGD", new BigDecimal("32.00"), null));
        for (Participant participant : participants) builder.participant(participant);
        return new Venue(builder.build());
    }

    private static Venue continuous(Participant... participants) {
        Venue venue = venue(participants);
        venue.advanceTo(LocalTime.of(10, 0));
        return venue;
    }

    private static NewOrder buy(String who, String id, long qty, String price) {
        return NewOrder.limit(who, id, SYM, Side.BUY, qty, price);
    }

    private static NewOrder sell(String who, String id, long qty, String price) {
        return NewOrder.limit(who, id, SYM, Side.SELL, qty, price);
    }

    private static <T extends Event> List<T> events(Venue venue, Class<T> type) {
        return venue.events().stream().filter(type::isInstance).map(type::cast).toList();
    }

    private static <T extends Event> T last(Venue venue, Class<T> type) {
        List<T> all = events(venue, type);
        assertFalse(all.isEmpty(), "no " + type.getSimpleName());
        return all.get(all.size() - 1);
    }

    private static void assertPrice(String expected, BigDecimal actual) {
        assertNotNull(actual, "price");
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "expected " + expected + " but was " + actual);
    }

    @Nested
    class ContinuousTrading {
        @Test
        void tradesAtTheRestingPriceInPriceThenTimePriority() {
            Venue venue = continuous();
            venue.submit(sell("S1", "a", 100, "32.10"));
            venue.submit(sell("S2", "b", 100, "32.05"));
            venue.submit(sell("S3", "c", 100, "32.05"));
            venue.submit(buy("B", "x", 300, "32.10"));

            List<Event.Trade> trades = events(venue, Event.Trade.class);
            assertEquals(3, trades.size());
            assertEquals("S2", trades.get(0).seller());
            assertPrice("32.05", trades.get(0).price());
            assertEquals("S3", trades.get(1).seller());
            assertEquals("S1", trades.get(2).seller());
            assertPrice("32.10", trades.get(2).price());
            assertEquals(Side.BUY, trades.get(2).aggressor());
        }

        @Test
        void partialFillsReportCumulativeQuantityAndAveragePrice() {
            Venue venue = continuous();
            venue.submit(sell("S", "a", 100, "32.00"));
            venue.submit(sell("S", "b", 300, "32.10"));
            venue.submit(buy("B", "x", 300, "32.10"));

            OrderView order = venue.order("B", "x");
            assertEquals(OrderStatus.FILLED, order.status());
            assertEquals(300, order.cumQty());
            assertPrice("32.066667", order.avgPrice()); // tick precision plus four decimals
            OrderView resting = venue.order("S", "b");
            assertEquals(OrderStatus.PARTIALLY_FILLED, resting.status());
            assertEquals(100, resting.leavesQty());
        }

        @Test
        void marketOrderSweepsAndCancelsTheUnfilledRemainder() {
            Venue venue = continuous();
            venue.submit(sell("S", "a", 100, "32.00"));
            venue.submit(sell("S", "b", 100, "33.00"));
            venue.submit(NewOrder.market("B", "m", SYM, Side.BUY, 300));

            assertEquals(2, events(venue, Event.Trade.class).size());
            Event.OrderCancelled cancelled = last(venue, Event.OrderCancelled.class);
            assertEquals(CancelReason.NO_LIQUIDITY, cancelled.reason());
            assertEquals(100, cancelled.cancelledQty());
            assertEquals(200, cancelled.cumQty());
        }

        @Test
        void immediateOrCancelNeverRests() {
            Venue venue = continuous();
            venue.submit(sell("S", "a", 100, "32.00"));
            venue.submit(buy("B", "x", 300, "32.00").withTimeInForce(TimeInForce.IOC));

            assertEquals(CancelReason.IOC_REMAINDER, last(venue, Event.OrderCancelled.class).reason());
            assertTrue(venue.depth(SYM, Side.BUY).isEmpty());
        }

        @Test
        void fillOrKillTradesNothingUnlessItCanFillCompletely() {
            Venue venue = continuous();
            venue.submit(sell("S", "a", 100, "32.00"));
            venue.submit(sell("S", "b", 100, "32.05"));
            venue.submit(buy("B", "kill", 300, "32.05").withTimeInForce(TimeInForce.FOK));
            assertEquals(CancelReason.FOK_UNFILLED, last(venue, Event.OrderCancelled.class).reason());
            assertTrue(events(venue, Event.Trade.class).isEmpty());

            venue.submit(buy("B", "fill", 200, "32.05").withTimeInForce(TimeInForce.FOK));
            assertEquals(OrderStatus.FILLED, venue.order("B", "fill").status());
        }

        @Test
        void topOfBookIsPublishedOnlyWhenItChanges() {
            Venue venue = continuous();
            venue.submit(buy("B", "x", 100, "31.90"));
            venue.submit(buy("B", "y", 100, "31.80"));
            venue.submit(sell("S", "a", 200, "32.10"));
            List<Event.BookTop> tops = events(venue, Event.BookTop.class);
            assertEquals(2, tops.size());
            Event.BookTop top = tops.get(1);
            assertPrice("31.90", top.bidPrice());
            assertEquals(100, top.bidQty());
            assertPrice("32.10", top.askPrice());
        }
    }

    @Nested
    class Admission {
        @Test
        void rejectsPricesOffTheTickGridAndQuantitiesOffTheLotSize() {
            Venue venue = continuous();
            venue.submit(buy("B", "tick", 100, "32.001"));
            assertEquals(RejectCode.INVALID_TICK, last(venue, Event.OrderRejected.class).code());
            venue.submit(buy("B", "lot", 150, "32.00"));
            assertEquals(RejectCode.INVALID_QUANTITY, last(venue, Event.OrderRejected.class).code());
        }

        @Test
        void rejectsDuplicateClientOrderIdsPerParticipant() {
            Venue venue = continuous();
            assertNotNull(venue.submit(buy("B", "x", 100, "31.00")));
            assertNull(venue.submit(buy("B", "x", 100, "31.00")));
            assertEquals(RejectCode.DUPLICATE_CLORDID, last(venue, Event.OrderRejected.class).code());
            assertNotNull(venue.submit(buy("C", "x", 100, "31.00")), "ids are scoped to the participant");
        }

        @Test
        void priceCollarUsesTheCurrentReferencePrice() {
            Venue venue = new Venue(VenueConfig.builder()
                .instrument(Instrument.of(SYM, "0.01", 100).withReferencePrice("100.00").withCollarPercent("5"))
                .startTime(LocalTime.of(10, 0)).build());
            assertNotNull(venue.submit(buy("B", "ok", 100, "105.00")));
            assertNull(venue.submit(buy("B", "far", 100, "105.01")));
            assertEquals(RejectCode.PRICE_OUTSIDE_COLLAR, last(venue, Event.OrderRejected.class).code());
        }

        @Test
        void positionCheckReservesQuantityOfOpenSellOrders() {
            Venue venue = continuous(Participant.of("A").withPositionCheck(true).withPosition(SYM, 300));
            assertNotNull(venue.submit(sell("A", "s1", 200, "33.00")));
            assertNull(venue.submit(sell("A", "s2", 200, "33.00")), "only 100 left after reserving 200");
            assertEquals(RejectCode.INSUFFICIENT_POSITION, last(venue, Event.OrderRejected.class).code());
            venue.cancel("A", "s1", null);
            assertNotNull(venue.submit(sell("A", "s3", 300, "33.00")), "cancelling releases the reservation");
        }

        @Test
        void currencyEntitlementAndMaximumOrderSize() {
            Venue venue = continuous(
                Participant.of("USD-only").withCurrencies(Set.of("USD")),
                Participant.of("small").withMaxOrderQty(500));
            venue.submit(buy("USD-only", "x", 100, "32.00"));
            assertEquals(RejectCode.CURRENCY_NOT_PERMITTED, last(venue, Event.OrderRejected.class).code());
            venue.submit(buy("small", "y", 600, "32.00"));
            assertEquals(RejectCode.EXCEEDS_MAX_QUANTITY, last(venue, Event.OrderRejected.class).code());
        }

        @Test
        void unknownParticipantsAreRejectedWhenAutoRegistrationIsOff() {
            Venue venue = new Venue(VenueConfig.builder().instrument(Instrument.of(SYM, "0.01", 1)).autoRegister(false)
                .participant(Participant.of("known")).build());
            assertNull(venue.submit(buy("stranger", "x", 1, "1.00")));
            assertEquals(RejectCode.UNKNOWN_PARTICIPANT, last(venue, Event.OrderRejected.class).code());
        }

        @Test
        void injectedRejectsHitOnlyTheNextOrders() {
            Venue venue = continuous();
            venue.injectRejects("B", 1, "Simulated venue outage");
            assertNull(venue.submit(buy("B", "x", 100, "31.00")));
            Event.OrderRejected rejected = last(venue, Event.OrderRejected.class);
            assertEquals(RejectCode.INJECTED, rejected.code());
            assertEquals("Simulated venue outage", rejected.text());
            assertNotNull(venue.submit(buy("B", "y", 100, "31.00")));
        }

        @Test
        void immediateOrdersAreRefusedOutsideContinuousTrading() {
            Venue venue = venue();
            venue.submit(buy("B", "x", 100, "32.00").withTimeInForce(TimeInForce.IOC));
            assertEquals(RejectCode.TIF_NOT_ALLOWED_IN_PHASE, last(venue, Event.OrderRejected.class).code());
        }
    }

    @Nested
    class SelfTradePrevention {
        private Venue withRestingSell(StpMode mode) {
            Venue venue = continuous(Participant.of("A").withStpMode(mode), Participant.of("other"));
            venue.submit(sell("A", "own", 100, "32.00"));
            venue.submit(sell("other", "theirs", 100, "32.05"));
            venue.submit(buy("A", "aggressor", 200, "32.05"));
            return venue;
        }

        @Test
        void cancelTakerStopsTheAggressor() {
            Venue venue = withRestingSell(StpMode.CANCEL_TAKER);
            assertEquals(OrderStatus.CANCELLED, venue.order("A", "aggressor").status());
            assertEquals(OrderStatus.NEW, venue.order("A", "own").status());
            assertTrue(events(venue, Event.Trade.class).isEmpty());
        }

        @Test
        void cancelMakerRemovesTheRestingOrderAndKeepsMatching() {
            Venue venue = withRestingSell(StpMode.CANCEL_MAKER);
            assertEquals(OrderStatus.CANCELLED, venue.order("A", "own").status());
            assertEquals(CancelReason.SELF_TRADE, events(venue, Event.OrderCancelled.class).get(0).reason());
            OrderView aggressor = venue.order("A", "aggressor");
            assertEquals(100, aggressor.cumQty());
            assertEquals(100, aggressor.leavesQty(), "the remainder rests");
        }

        @Test
        void cancelBothRemovesBoth() {
            Venue venue = withRestingSell(StpMode.CANCEL_BOTH);
            assertEquals(OrderStatus.CANCELLED, venue.order("A", "own").status());
            assertEquals(OrderStatus.CANCELLED, venue.order("A", "aggressor").status());
        }

        @Test
        void noneAllowsTheSelfTrade() {
            Venue venue = withRestingSell(StpMode.NONE);
            assertEquals("A", events(venue, Event.Trade.class).get(0).seller());
        }

        @Test
        void stpGroupsSpanParticipants() {
            Venue venue = continuous(
                Participant.of("desk1").withStpGroup("firm").withStpMode(StpMode.CANCEL_TAKER),
                Participant.of("desk2").withStpGroup("firm"));
            venue.submit(sell("desk2", "s", 100, "32.00"));
            venue.submit(buy("desk1", "b", 100, "32.00"));
            assertTrue(events(venue, Event.Trade.class).isEmpty());
        }
    }

    @Nested
    class CancelAndReplace {
        @Test
        void quantityDecreaseKeepsTimePriority() {
            Venue venue = continuous();
            venue.submit(buy("A", "a", 300, "32.00"));
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.replace("A", "a", "a2", 200L, null);

            Event.OrderReplaced replaced = last(venue, Event.OrderReplaced.class);
            assertTrue(replaced.priorityKept());
            assertEquals(200, venue.order("B", "b").queueAhead());
            venue.submit(sell("S", "s", 100, "32.00"));
            assertEquals("A", last(venue, Event.Trade.class).buyer());
        }

        @Test
        void priceChangeOrQuantityIncreaseLosesTimePriority() {
            Venue venue = continuous();
            venue.submit(buy("A", "a", 100, "32.00"));
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.replace("A", "a", "a2", 200L, null);
            assertFalse(last(venue, Event.OrderReplaced.class).priorityKept());
            assertEquals(100, venue.order("A", "a2").queueAhead());
            venue.submit(sell("S", "s", 100, "32.00"));
            assertEquals("B", last(venue, Event.Trade.class).buyer());
        }

        @Test
        void amendingIntoTheSpreadTradesImmediately() {
            Venue venue = continuous();
            venue.submit(sell("S", "s", 100, "32.10"));
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.replace("B", "b", "b2", null, new BigDecimal("32.10"));
            Event.Trade trade = last(venue, Event.Trade.class);
            assertEquals(Side.BUY, trade.aggressor());
            assertEquals(OrderStatus.FILLED, venue.order("B", "b2").status());
        }

        @Test
        void reducingBelowTheFilledQuantityCompletesTheOrder() {
            Venue venue = continuous();
            venue.submit(buy("B", "b", 300, "32.00"));
            venue.submit(sell("S", "s", 200, "32.00"));
            venue.replace("B", "b", "b2", 100L, null);
            OrderView order = venue.order("B", "b2");
            assertEquals(OrderStatus.FILLED, order.status());
            assertEquals(200, order.quantity());
            assertTrue(venue.depth(SYM, Side.BUY).isEmpty());
        }

        @Test
        void cancelRejectsExplainWhy() {
            Venue venue = continuous();
            venue.cancel("B", "nope", "c1");
            assertEquals(RejectCode.UNKNOWN_ORDER, last(venue, Event.CancelRejected.class).code());
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.submit(sell("S", "s", 100, "32.00"));
            venue.cancel("B", "b", "c2");
            Event.CancelRejected tooLate = last(venue, Event.CancelRejected.class);
            assertEquals(RejectCode.TOO_LATE, tooLate.code());
            assertEquals(OrderStatus.FILLED, tooLate.orderStatus());
        }

        @Test
        void requestedCancelCarriesBothClientOrderIds() {
            Venue venue = continuous();
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.cancel("B", "b", "cxl-1");
            Event.OrderCancelled cancelled = last(venue, Event.OrderCancelled.class);
            assertEquals("cxl-1", cancelled.clOrdId());
            assertEquals("b", cancelled.origClOrdId());
            assertEquals(OrderStatus.CANCELLED, venue.order("B", "cxl-1").status());
            assertEquals(OrderStatus.CANCELLED, venue.order("B", "b").status());
        }
    }

    @Nested
    class PhasesAndAuctions {
        @Test
        void openingCallPublishesIndicationsAndUncrossesAtTheOpen() {
            Venue venue = venue();
            venue.submit(buy("B", "b1", 300, "32.20"));
            assertTrue(events(venue, Event.AuctionIndication.class).isEmpty(), "not crossed yet");
            venue.submit(sell("S", "s1", 200, "32.00"));
            Event.AuctionIndication indication = last(venue, Event.AuctionIndication.class);
            assertEquals(200, indication.pairedQty());
            assertEquals(100, indication.surplusQty());
            assertEquals(Side.BUY, indication.surplusSide());
            assertPrice("32.20", indication.price());

            venue.advanceTo(LocalTime.of(9, 30));
            Event.AuctionCompleted auction = venue.lastAuction(SYM);
            assertEquals(AuctionType.OPENING, auction.auction());
            assertPrice("32.20", auction.price());
            assertEquals(AuctionRule.SURPLUS_SIDE, auction.rule());
            assertEquals(Phase.CONTINUOUS, venue.phase(SYM));
            assertEquals(100, venue.order("B", "b1").leavesQty(), "the remainder carries into continuous trading");
            assertEquals(LocalTime.of(9, 30), last(venue, Event.Trade.class).time());
        }

        @Test
        void auctionAllocatesByPriceThenTime() {
            // Xetra example 8: two bids of 300 at 200 against 400 offered; the earlier bid fills completely.
            Venue venue = new Venue(VenueConfig.builder().instrument(Instrument.of(SYM, "1", 1)).build());
            venue.submit(NewOrder.limit("B1", "early", SYM, Side.BUY, 300, "200"));
            venue.submit(NewOrder.limit("B2", "late", SYM, Side.BUY, 300, "200"));
            venue.submit(NewOrder.limit("S", "s", SYM, Side.SELL, 400, "200"));
            venue.advanceTo(LocalTime.of(9, 30));
            assertEquals(OrderStatus.FILLED, venue.order("B1", "early").status());
            assertEquals(100, venue.order("B2", "late").cumQty());
            assertEquals(200, venue.lastAuction(SYM).surplusQty());
        }

        @Test
        void unexecutedMarketAndAtTheOpenOrdersDoNotSurviveTheOpeningAuction() {
            Venue venue = venue();
            venue.submit(NewOrder.market("B", "mkt", SYM, Side.BUY, 500));
            venue.submit(buy("B", "opg", 100, "31.00").withTimeInForce(TimeInForce.AT_THE_OPEN));
            venue.submit(buy("B", "day", 100, "31.00"));
            venue.submit(sell("S", "s", 200, "32.00"));
            venue.advanceTo(LocalTime.of(9, 30));
            assertEquals(OrderStatus.CANCELLED, venue.order("B", "mkt").status());
            assertEquals(200, venue.order("B", "mkt").cumQty());
            assertEquals(OrderStatus.CANCELLED, venue.order("B", "opg").status());
            assertEquals(OrderStatus.NEW, venue.order("B", "day").status());
        }

        @Test
        void atTheCloseOrdersWaitHiddenAndOnlyTradeInTheClosingAuction() {
            Venue venue = continuous();
            venue.submit(NewOrder.market("B", "moc", SYM, Side.BUY, 300).withTimeInForce(TimeInForce.AT_THE_CLOSE));
            venue.submit(sell("S", "s", 100, "32.00"));
            assertTrue(events(venue, Event.Trade.class).isEmpty(), "MOC does not trade in continuous trading");
            assertTrue(venue.depth(SYM, Side.BUY).isEmpty());

            venue.advanceTo(LocalTime.of(16, 0));
            assertEquals(Phase.CLOSING_CALL, venue.phase(SYM));
            assertEquals(300, venue.marketQuantity(SYM, Side.BUY));
            venue.advanceTo(LocalTime.of(16, 5));
            Event.AuctionCompleted close = venue.lastAuction(SYM);
            assertEquals(AuctionType.CLOSING, close.auction());
            assertPrice("32.00", close.price());
            OrderView moc = venue.order("B", "moc");
            assertEquals(100, moc.cumQty());
            assertEquals(OrderStatus.CANCELLED, moc.status());
            assertEquals(Phase.CLOSED, venue.phase(SYM));
            assertPrice("32.00", venue.stats(SYM).closePrice());
        }

        @Test
        void dayOrdersExpireAtTheCloseAndGoodTillCancelledOrdersStay() {
            Venue venue = continuous();
            venue.submit(buy("B", "day", 100, "31.00"));
            venue.submit(buy("B", "gtc", 100, "31.00").withTimeInForce(TimeInForce.GTC));
            venue.advanceTo(LocalTime.of(17, 0));
            assertEquals(OrderStatus.EXPIRED, venue.order("B", "day").status());
            assertEquals(OrderStatus.NEW, venue.order("B", "gtc").status());
            venue.submit(buy("B", "late", 100, "31.00"));
            assertEquals(RejectCode.MARKET_CLOSED, last(venue, Event.OrderRejected.class).code());
        }

        @Test
        void haltCollectsOrdersAndResumeReopensWithAnAuction() {
            Venue venue = continuous();
            venue.submit(buy("B", "b", 100, "32.00"));
            venue.halt(SYM);
            assertEquals(Phase.HALTED, venue.phase(SYM));
            venue.submit(sell("S", "s", 100, "31.90"));
            assertTrue(events(venue, Event.Trade.class).isEmpty(), "no matching while halted");
            assertEquals(AuctionType.REOPENING, last(venue, Event.AuctionIndication.class).auction());

            venue.advanceTo(LocalTime.of(10, 15));
            venue.resume(SYM);
            assertEquals(AuctionType.REOPENING, venue.lastAuction(SYM).auction());
            assertPrice("32.00", last(venue, Event.Trade.class).price());
            assertEquals(Phase.CONTINUOUS, venue.phase(SYM));
        }

        @Test
        void timeCannotRunBackwards() {
            Venue venue = continuous();
            assertThrows(IllegalArgumentException.class, () -> venue.advanceTo(LocalTime.of(9, 0)));
        }
    }

    @Test
    void positionsNetToZeroAndTrackEachParticipant() {
        Venue venue = continuous();
        venue.submit(sell("S", "s", 300, "32.00"));
        venue.submit(buy("B1", "b1", 100, "32.00"));
        venue.submit(buy("B2", "b2", 200, "32.00"));
        assertEquals(Map.of("B1", Map.of(SYM, 100L), "B2", Map.of(SYM, 200L), "S", Map.of(SYM, -300L)),
            venue.allPositions());
    }
}
