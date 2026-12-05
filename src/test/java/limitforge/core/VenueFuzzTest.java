package limitforge.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Seeded random command streams across a whole trading day. After every command the venue must
 * satisfy its invariants, and replaying the same stream must reproduce the same events.
 */
class VenueFuzzTest {
    private static final List<String> SYMBOLS = List.of("AAA", "BBB", "CCC");
    // AAA's tick depends on the price: 0.005 below 10.00, 0.01 from 10.00.
    private static final Instrument AAA = new Instrument("AAA", null, 10, null, new BigDecimal("10.00"), null)
        .withTickTable(Map.of(BigDecimal.ZERO, new BigDecimal("0.005"), BigDecimal.TEN, new BigDecimal("0.01")));
    // BBB has price ranges: big moves interrupt trading, and some interruptions stay extended until resumed.
    private static final Instrument BBB = new Instrument("BBB", new BigDecimal("0.5"), 1, null, null, null)
        .withPriceRanges("3", "6", java.time.Duration.ofSeconds(30));
    // CCC has Limit Up-Limit Down bands (Tier 1: 5%), and orders priced through them; and a round lot of
    // 10, so most of its orders are odd lots and its quote adds up levels.
    private static final Instrument CCC = new Instrument("CCC", new BigDecimal("0.01"), 1, null, new BigDecimal("20.00"), null)
        .withLuld(1).withRoundLot(10);
    // IDX is the circuit breaker index, outside the random stream: it trades only at fixed steps.
    private static final Instrument IDX = new Instrument("IDX", new BigDecimal("0.01"), 1, null, new BigDecimal("100.00"), null);
    private static final List<String> PEOPLE = List.of("p1", "p2", "p3", "p4", "p5");
    /** Nasdaq's: MOO/LOO 2 minutes before the open, their cancels 5; MOC 5 minutes before the close, LOC 2, cancels 10. */
    private static final AuctionCutoffs CUTOFFS = new AuctionCutoffs(java.time.Duration.ofMinutes(2), java.time.Duration.ofMinutes(2),
        java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(5), java.time.Duration.ofMinutes(2), java.time.Duration.ofMinutes(10));

    /** Tight bands, so the random prices reach them: market collar 1% (at least 0.01), limit protection 3% (at least 0.05). */
    private static final PriceProtection PROTECTION = new PriceProtection(
        new PriceProtection.Band(BigDecimal.ONE, new BigDecimal("0.01")),
        new PriceProtection.Band(new BigDecimal("3"), new BigDecimal("0.05")));

    @Test
    void invariantsHoldForManySeeds() {
        Map<String, Integer> seen = new HashMap<>();
        for (long seed = 1; seed <= 40; seed++) {
            Map<String, Phase> phases = new HashMap<>();
            Set<String> tripped = new java.util.HashSet<>();
            for (Event event : run(seed, true)) {
                String key = event.getClass().getSimpleName();
                // Tripped market maker protection: no quote side is set there until a reset or a new day.
                if (event instanceof Event.DayStarted) tripped.clear();
                if (event instanceof Event.QuoteProtectionTriggered t) tripped.add(t.participant() + " " + t.symbol());
                if (event instanceof Event.QuoteProtectionReset r) tripped.removeIf(k -> k.startsWith(r.participant() + " "));
                if (event instanceof Event.OrderAccepted a && a.clOrdId().contains(":e:")) {
                    assertFalse(tripped.contains(a.participant() + " " + a.symbol()), "seed " + seed + ": quote set while tripped: " + a);
                }
                if (event instanceof Event.OrderReplaced r && r.clOrdId().contains(":e:")) {
                    assertFalse(tripped.contains(r.participant() + " " + r.symbol()), "seed " + seed + ": quote moved while tripped: " + r);
                }
                if (event instanceof Event.PhaseChanged changed) {
                    phases.put(changed.symbol(), changed.phase());
                    if (changed.phase().isExtended()) key += ":" + changed.phase();
                }
                if (event instanceof Event.Trade trade && trade.auction() == null
                    && phases.getOrDefault(trade.symbol(), Phase.CLOSED).isExtended()) {
                    key += ":EXTENDED_HOURS";
                }
                if (event instanceof Event.OrderCancelled cancelled) key += ":" + cancelled.reason();
                if (event instanceof Event.AuctionCompleted auction && auction.volume() > 0) key += ":" + auction.auction();
                if (event instanceof Event.CancelRejected rejected && rejected.code() == RejectCode.TOO_LATE
                    && rejected.text().contains("before the")) {
                    key += ":CUTOFF";
                }
                if (event instanceof Event.OrderRejected rejected && (rejected.code() == RejectCode.THROTTLED || rejected.code() == RejectCode.TOO_LATE
                    || rejected.code() == RejectCode.WOULD_TAKE_LIQUIDITY || rejected.code() == RejectCode.SHORT_SALE_PRICE_TEST
                    || rejected.code() == RejectCode.PRICE_PROTECTION || rejected.code() == RejectCode.EXCEEDS_MAX_NOTIONAL
                    || rejected.code() == RejectCode.CREDIT_LIMIT || rejected.code() == RejectCode.DUPLICATE_ORDER
                    || rejected.code() == RejectCode.RESTRICTED_SYMBOL || rejected.code() == RejectCode.BLOCKED)) {
                    key += ":" + rejected.code();
                }
                if (event instanceof Event.VolatilityInterruption vi) {
                    key += ":" + ("LULD".equals(vi.range()) ? (vi.price().compareTo(vi.referencePrice()) == 0 ? "LULD" : "LULD_EXTENDED")
                        : vi.endsAt() == null ? "EXTENDED" : vi.auction());
                }
                if (event instanceof Event.LimitStateChanged limit) key += ":" + limit.state();
                if (event instanceof Event.MarketWideHalt halt) key += ":" + halt.level() + (halt.price() == null ? "" : ":INDEX");
                if (event instanceof Event.OrderRepriced repriced && repriced.price() == null) key += ":OFF_BOOK";
                if (event instanceof Event.ParticipantBlocked blocked) key += ":" + blocked.reason();
                seen.merge(key, 1, Integer::sum);
            }
        }
        // The streams must actually exercise the interesting paths, or the invariants prove nothing.
        for (String required : List.of("Trade", "OrderReplaced", "CancelRejected", "AuctionIndication",
            "AuctionCompleted:OPENING", "AuctionCompleted:CLOSING", "AuctionCompleted:REOPENING",
            "OrderCancelled:SELF_TRADE", "OrderCancelled:FOK_UNFILLED", "OrderCancelled:MIN_QTY_UNFILLED", "OrderCancelled:IOC_REMAINDER",
            "OrderCancelled:EXPIRED", "OrderCancelled:AUCTION_REMAINDER", "OrderRejected", "OrderRejected:THROTTLED", "PeakRefreshed",
            "VolatilityInterruption:VOLATILITY", "VolatilityInterruption:EXTENDED", "AuctionCompleted:VOLATILITY",
            "OrderCancelled:OUTSIDE_PRICE_RANGE", "OrderTriggered", "TradeBusted", "FillBusted", "TradeCorrected", "FillCorrected", "DayStarted",
            "OrderRejected:WOULD_TAKE_LIQUIDITY", "OrderCancelled:POST_ONLY_CALL_PHASE",
            "ShortSaleRestricted", "OrderRepriced", "OrderRejected:SHORT_SALE_PRICE_TEST", "OrderCancelled:SHORT_SALE_PRICE_TEST",
            "OrderCancelled:PEG_OUTSIDE_CONTINUOUS", "OrderCancelled:NO_MIDPOINT", "OrderRepriced:OFF_BOOK",
            "PriceBand", "LimitStateChanged:LIMIT_UP", "LimitStateChanged:LIMIT_DOWN", "LimitStateChanged:NORMAL",
            "OrderCancelled:PRICE_BAND", "VolatilityInterruption:LULD", "VolatilityInterruption:LULD_EXTENDED",
            "MarketWideHalt:1", "MarketWideHalt:2:INDEX", "MarketWideHalt:3",
            "PhaseChanged:PRE_MARKET", "PhaseChanged:POST_MARKET", "Trade:EXTENDED_HOURS",
            "OrderRejected:TOO_LATE", "CancelRejected:CUTOFF", "OrderCancelled:MARKET_COLLAR", "OrderRejected:PRICE_PROTECTION",
            "OrderRejected:EXCEEDS_MAX_NOTIONAL", "OrderRejected:CREDIT_LIMIT", "OrderRejected:DUPLICATE_ORDER",
            "OrderRejected:RESTRICTED_SYMBOL", "OrderRejected:BLOCKED", "ParticipantBlocked:CREDIT_LIMIT",
            "ParticipantBlocked:KILL_SWITCH", "ParticipantUnblocked", "OrderCancelled:RISK_LIMIT", "OrderCancelled:KILL_SWITCH",
            "QuoteProtectionTriggered", "QuoteProtectionReset", "OrderCancelled:QUOTE_PROTECTION")) {
            assertTrue(seen.getOrDefault(required, 0) > 0, "never produced " + required + ": " + seen);
        }
    }

    @Test
    void sameInputsProduceIdenticalEvents() {
        for (long seed = 100; seed < 105; seed++) {
            List<Event> first = run(seed, false);
            List<Event> second = run(seed, false);
            assertEquals(first, second, "seed " + seed);
        }
    }

    /**
     * The venue for one seed. Every fourth seed has US extended hours: closed from the 8:00 start, a
     * pre-market session from 9:00 to the 9:30 open, and a post-market session from the 16:05 close to 16:20.
     */
    private static VenueConfig config(long seed) {
        // IDX stands in for the market index: a decline from its previous close halts every instrument.
        VenueConfig.Builder builder = VenueConfig.builder().startTime(LocalTime.of(8, 0)).circuitBreakerIndex("IDX");
        if (seed % 4 == 1) builder.auctionCutoffs(CUTOFFS); // and every fourth other one has Nasdaq's auction cutoffs
        if (seed % 4 == 2) builder.priceProtection(PROTECTION); // and another fourth market collars and limit protection
        if (seed % 4 == 0) {
            builder.schedule(new Schedule(LocalTime.of(9, 30), LocalTime.of(16, 0), LocalTime.of(16, 5),
                LocalTime.of(9, 0), LocalTime.of(16, 20)));
        }
        builder.instrument(AAA);
        builder.instrument(BBB);
        builder.instrument(CCC);
        builder.instrument(IDX);
        // And the last fourth pre-trade risk limits: p1 a notional per order, p2 a credit limit that
        // cancels its orders when breached, p3 a duplicate check, p4 a restricted symbol.
        boolean risky = seed % 4 == 3;
        builder.participant(Participant.of("p1").withStpMode(StpMode.CANCEL_TAKER)
            .withQuoteProtection(new QuoteProtection(java.time.Duration.ofSeconds(10), 60, 5, 300))
            .withRisk(risky ? new RiskLimits(new BigDecimal("600"), null, false, 0, null, Set.of()) : null));
        builder.participant(Participant.of("p2").withStpMode(StpMode.CANCEL_MAKER).withStpGroup("firm")
            .withRisk(risky ? new RiskLimits(null, new BigDecimal("15000"), true, 0, null, Set.of()) : null));
        builder.participant(Participant.of("p3").withStpMode(StpMode.CANCEL_BOTH).withStpGroup("firm")
            .withRisk(risky ? new RiskLimits(null, null, false, 1, java.time.Duration.ofSeconds(30), Set.of()) : null));
        builder.participant(Participant.of("p4").withPositionCheck(true).withPosition("AAA", 500).withPosition("BBB", 50)
            .withRisk(risky ? new RiskLimits(null, null, false, 0, null, Set.of("CCC")) : null));
        builder.participant(Participant.of("p5").withMaxMessagesPerSecond(1));
        // Background flow trades with the random orders, so its ticks are covered by the same invariants.
        builder.flow(new Flow("AAA", java.time.Duration.ofSeconds(30), 42, null, 3, 2, 2, 1, 5, 0.5, null, null));
        return builder.build();
    }

    private static List<Event> run(long seed, boolean check) {
        Random random = new Random(seed);
        Random corrections = new Random(~seed); // apart, so corrections leave the order stream as it was
        Venue venue = new Venue(config(seed));
        Map<String, List<String>> ids = new HashMap<>();
        // last checked seq, fill quantity, trade quantity, p4's busted buys of AAA, of BBB, today's trade quantity, p4's of CCC
        long[] tally = new long[7];
        Map<Long, BigDecimal[]> stops = new HashMap<>(); // waiting stop → {stop, high, low} of trades since entry
        // Trades that are not last-sale eligible (in an extended-hours session, or odd lots): they trigger no stops.
        Set<Long> extendedTrades = new HashSet<>();
        Map<String, Long> auctionVolume = new HashMap<>();
        List<Long> trades = new ArrayList<>(); // ids of trades not busted yet
        Map<Long, TradeAt> standing = new HashMap<>(); // every trade not busted, at its current price
        int[] today = {1};
        // The short sale price test: restricted through which day, per symbol; breaches found by the listener.
        Map<String, Integer> restrictedThrough = new HashMap<>();
        List<String> breaches = new ArrayList<>();
        Map<Long, BigDecimal> collars = new HashMap<>(); // market order → the worst price it may trade at
        Map<Long, BigDecimal> limits = new HashMap<>(); // limit order → its price, unless the venue ever re-priced it
        Set<String> blockedNow = new HashSet<>(); // participants whose order entry is blocked
        Map<String, BigDecimal> executed = new HashMap<>(); // today's executed notional per participant
        Map<String, Event.BookTop> tops = new HashMap<>();
        venue.addListener(event -> {
            if (event instanceof Event.BookTop top) tops.put(top.symbol(), top);
            // Pre-trade risk: nothing accepted from a blocked participant, over its notional, on its
            // restricted list, or taking it over its credit limit (open orders plus today's executions).
            if (event instanceof Event.ParticipantBlocked blocked) blockedNow.add(blocked.participant());
            if (event instanceof Event.ParticipantUnblocked unblocked) blockedNow.remove(unblocked.participant());
            if (event instanceof Event.DayStarted) executed.clear();
            if (event instanceof Event.Trade trade) {
                BigDecimal value = trade.price().multiply(BigDecimal.valueOf(trade.quantity()));
                executed.merge(trade.buyer(), value, BigDecimal::add);
                executed.merge(trade.seller(), value, BigDecimal::add);
            }
            if (event instanceof Event.OrderAccepted accepted) {
                RiskLimits risk = participantRisk(venue, accepted.participant());
                if (blockedNow.contains(accepted.participant())) breaches.add("order accepted while blocked: " + accepted);
                if (risk.restrictedSymbols().contains(accepted.symbol())) breaches.add("restricted symbol accepted: " + accepted);
                if (risk.maxOrderNotional() != null && accepted.price() != null && accepted.orderType() != OrderType.MIDPOINT_PEG
                    && accepted.price().multiply(BigDecimal.valueOf(accepted.quantity())).compareTo(risk.maxOrderNotional()) > 0) {
                    breaches.add("order over the notional limit accepted: " + accepted);
                }
                if (risk.creditLimit() != null && accepted.price() != null
                    && exposureOf(venue, executed, accepted.participant()).compareTo(risk.creditLimit()) > 0) {
                    breaches.add("order accepted over the credit limit: " + accepted);
                }
            }
            if (event instanceof Event.OrderReplaced replaced && blockedNow.contains(replaced.participant())) {
                breaches.add("order replaced while blocked: " + replaced);
            }
            if (event instanceof Event.OrderAccepted accepted && accepted.orderType() == OrderType.LIMIT) {
                limits.put(accepted.orderId(), accepted.price());
            }
            if (event instanceof Event.OrderRepriced repriced) limits.remove(repriced.orderId()); // its own limit differs now
            // A replace to a new price beyond the limit protection is refused in continuous trading.
            if (event instanceof Event.OrderReplaced replaced && limits.containsKey(replaced.orderId())) {
                BigDecimal before = limits.put(replaced.orderId(), replaced.price());
                OrderView order = venue.order(replaced.orderId());
                BigDecimal quoted = quote(venue, replaced.symbol(), replaced.side().opposite());
                PriceProtection.Band band = venue.config().priceProtection().limitProtection();
                if (band != null && quoted != null && replaced.price().compareTo(before) != 0
                    && venue.phase(replaced.symbol()) == Phase.CONTINUOUS
                    && order.timeInForce() != TimeInForce.AT_THE_OPEN && order.timeInForce() != TimeInForce.AT_THE_CLOSE) {
                    BigDecimal best = quoted;
                    BigDecimal distance = band.distance(best, best);
                    if (replaced.side() == Side.BUY ? replaced.price().compareTo(best.add(distance)) > 0
                        : replaced.price().compareTo(best.subtract(distance)) < 0) {
                        breaches.add("limit order replaced beyond the limit protection from " + best + ": " + replaced);
                    }
                }
            }
            // A market order arriving in continuous trading never trades beyond its collar, and no limit
            // order priced beyond the limit protection is accepted then.
            PriceProtection protection = venue.config().priceProtection();
            if (event instanceof Event.OrderAccepted accepted && venue.phase(accepted.symbol()) == Phase.CONTINUOUS
                && accepted.timeInForce() != TimeInForce.AT_THE_OPEN && accepted.timeInForce() != TimeInForce.AT_THE_CLOSE) {
                Side contra = accepted.side().opposite();
                BigDecimal best = quote(venue, accepted.symbol(), contra);
                Instrument instrument = venue.config().instruments().stream()
                    .filter(i -> i.symbol().equals(accepted.symbol())).findFirst().orElseThrow();
                if (best != null && accepted.orderType() == OrderType.MARKET && protection.marketCollar() != null) {
                    BigDecimal distance = protection.marketCollar().distance(best, best);
                    collars.put(accepted.orderId(), accepted.side() == Side.BUY ? instrument.floorToTick(best.add(distance))
                        : instrument.ceilToTick(best.subtract(distance)));
                }
                if (best != null && accepted.orderType() == OrderType.LIMIT && protection.limitProtection() != null) {
                    BigDecimal distance = protection.limitProtection().distance(best, best);
                    boolean beyond = accepted.side() == Side.BUY ? accepted.price().compareTo(best.add(distance)) > 0
                        : accepted.price().compareTo(best.subtract(distance)) < 0;
                    if (beyond) breaches.add("limit order accepted beyond the limit protection from " + best + ": " + accepted);
                }
            }
            if (event instanceof Event.Trade trade && trade.auction() == null && trade.aggressor() != null) {
                long taker = trade.aggressor() == Side.BUY ? trade.buyOrderId() : trade.sellOrderId();
                BigDecimal collar = collars.get(taker);
                if (collar != null && (trade.aggressor() == Side.BUY ? trade.price().compareTo(collar) > 0
                    : trade.price().compareTo(collar) < 0)) {
                    breaches.add("market order traded beyond its collar " + collar + ": " + trade);
                }
            }
            if (event instanceof Event.ShortSaleRestricted restricted) {
                restrictedThrough.put(restricted.symbol(), restricted.throughDay());
            }
            // Under the test a short sale (not exempt) may not trade at or below the best displayed bid,
            // so in continuous trading it only takes hidden bids above it: never a displayed one. (With a
            // round lot the bid is the round-lot quote, and odd lots above it may be displayed.)
            if (event instanceof Event.Trade trade && trade.auction() == null && trade.aggressor() == Side.SELL
                && instrument(trade.symbol()).roundLot() == instrument(trade.symbol()).lotSize()
                && venue.order(trade.sellOrderId()).shortSale() == ShortSale.SHORT
                && !venue.order(trade.buyOrderId()).hidden() && venue.order(trade.buyOrderId()).orderType() != OrderType.MIDPOINT_PEG
                && restrictedThrough.getOrDefault(trade.symbol(), 0) >= today[0]) {
                breaches.add("short sale hit the bid under the price test: " + trade);
            }
            // Under Limit Up-Limit Down nothing trades outside the bands in continuous trading.
            if (event instanceof Event.Trade trade && trade.auction() == null && venue.priceBand(trade.symbol()) != null) {
                Event.PriceBand band = venue.priceBand(trade.symbol());
                if (trade.price().compareTo(band.lower()) < 0 || trade.price().compareTo(band.upper()) > 0) {
                    breaches.add("trade outside the price band " + band + ": " + trade);
                }
            }
            // An odd lot (less than a round lot; for an auction, all it executed) is volume only.
            if (event instanceof Event.AuctionCompleted completed) auctionVolume.put(completed.symbol(), completed.volume());
            if (event instanceof Event.Trade trade && (trade.auction() == null ? trade.quantity()
                : auctionVolume.getOrDefault(trade.symbol(), 0L)) < instrument(trade.symbol()).roundLot()) {
                extendedTrades.add(trade.tradeId());
            }
            // A trade in an extended-hours session, a cross there too, is volume only (and triggers no stop).
            if (event instanceof Event.Trade trade && venue.phase(trade.symbol()).isExtended()) extendedTrades.add(trade.tradeId());
            // In an extended-hours session only orders eligible for it trade.
            if (event instanceof Event.Trade trade && trade.auction() == null && venue.phase(trade.symbol()).isExtended()) {
                if (!venue.order(trade.buyOrderId()).extendedHours() || !venue.order(trade.sellOrderId()).extendedHours()) {
                    breaches.add("regular-hours order traded in " + venue.phase(trade.symbol()) + ": " + trade);
                }
            }
            // No auction-only order is accepted after its entry cutoff, or cancelled by its owner after the cancel cutoff.
            AuctionCutoffs cutoffs = venue.config().auctionCutoffs();
            if (event instanceof Event.OrderAccepted accepted && accepted.timeInForce() == TimeInForce.AT_THE_CLOSE) {
                LocalTime cutoff = AuctionCutoffs.at(accepted.orderType() == OrderType.MARKET ? cutoffs.marketOnClose()
                    : cutoffs.limitOnClose(), venue.schedule().close());
                if (cutoff != null && !accepted.time().isBefore(cutoff)) breaches.add("on-close order after its cutoff: " + accepted);
            }
            if (event instanceof Event.OrderAccepted accepted && accepted.timeInForce() == TimeInForce.AT_THE_OPEN) {
                LocalTime cutoff = AuctionCutoffs.at(accepted.orderType() == OrderType.MARKET ? cutoffs.marketOnOpen()
                    : cutoffs.limitOnOpen(), venue.schedule().open());
                if (cutoff != null && !accepted.time().isBefore(cutoff)) breaches.add("on-open order after its cutoff: " + accepted);
            }
            if (event instanceof Event.OrderCancelled cancelled
                && (cancelled.reason() == CancelReason.REQUESTED || cancelled.reason() == CancelReason.MASS_CANCEL)) {
                TimeInForce tif = venue.order(cancelled.orderId()).timeInForce();
                LocalTime cutoff = tif == TimeInForce.AT_THE_OPEN ? AuctionCutoffs.at(cutoffs.cancelOnOpen(), venue.schedule().open())
                    : tif == TimeInForce.AT_THE_CLOSE ? AuctionCutoffs.at(cutoffs.cancelOnClose(), venue.schedule().close()) : null;
                if (cutoff != null && !cancelled.time().isBefore(cutoff)) breaches.add("auction-only order cancelled after the cutoff: " + cancelled);
            }
            // Nothing trades during a market-wide halt; after a Level 3 halt nothing trades again that day.
            if (event instanceof Event.Trade trade && (venue.marketHalted(trade.symbol()) || venue.marketWideHalt() == 3)) {
                breaches.add("trade during a market-wide halt: " + trade);
            }
            if (event instanceof Event.Trade trade) {
                trades.add(trade.tradeId());
                standing.put(trade.tradeId(), new TradeAt(trade.symbol(), trade.price(), trade.quantity(), trade.buyOrderId(),
                    trade.sellOrderId(), today[0]));
            }
            if (event instanceof Event.TradeBusted busted) {
                trades.remove(busted.tradeId());
                standing.remove(busted.tradeId());
            }
            if (event instanceof Event.TradeCorrected corrected) {
                standing.computeIfPresent(corrected.tradeId(), (id, t) -> t.at(corrected.price()));
            }
            if (event instanceof Event.DayStarted started) {
                trades.clear(); // only today's trades can be busted or corrected
                today[0] = started.day();
            }
        });
        int nextId = 0;
        LocalTime time = LocalTime.of(8, 0);
        for (int step = 0; step < 3000; step++) {
            if (step == 1500) { // a second trading day: GTC orders and stops carry over
                if (venue.now().isBefore(LocalTime.of(16, 30))) venue.advanceTo(LocalTime.of(16, 30));
                for (String symbol : SYMBOLS) { // an extended closing interruption only ends when resumed
                    if (venue.phase(symbol) == Phase.VOLATILITY_INTERRUPTION) venue.resume(symbol);
                }
                if (check) checkInvariants(venue, seed, step, tally, stops, extendedTrades);
                venue.nextDay();
                time = LocalTime.of(8, 0);
            }
            // Bursts of messages at the same instant exercise p5's message throttle.
            if (random.nextInt(4) > 0) time = time.plusNanos(random.nextInt(40_000) * 1_000_000L);
            if (time.isAfter(LocalTime.of(16, 30))) {
                if (step >= 1500) break;
                step = 1499; // on to the next day
                continue;
            }
            venue.advanceTo(time);
            String who = PEOPLE.get(random.nextInt(PEOPLE.size()));
            String symbol = SYMBOLS.get(random.nextInt(SYMBOLS.size()));
            int action = random.nextInt(100);
            // Now and then the venue busts an earlier trade, in any phase.
            if (random.nextInt(40) == 0 && !trades.isEmpty()) venue.bust(trades.get(random.nextInt(trades.size())));
            // And corrects one's price by a few ticks.
            if (corrections.nextInt(60) == 0 && !trades.isEmpty()) {
                long id = trades.get(corrections.nextInt(trades.size()));
                TradeAt trade = standing.get(id);
                Instrument instrument = instrument(trade.symbol());
                int ticks = corrections.nextInt(3) + 1;
                // From the tick grid: a midpoint peg's trade can be between ticks, a correction cannot.
                BigDecimal price = instrument.step(instrument.floorToTick(trade.price()), corrections.nextBoolean() ? ticks : -ticks);
                if (price.signum() <= 0) price = instrument.tickAbove(trade.price());
                if (price.compareTo(trade.price()) == 0) price = instrument.tickAbove(price);
                venue.correct(id, price);
            }
            // The operator starts the short sale price test (no random draw): AAA on day 1, BBB on day 2.
            if (step == 300) venue.restrictShortSales("AAA");
            if (step == 1800) venue.restrictShortSales("BBB");
            // The operator halts the whole market: Level 1 on day 1, Level 3 late on day 2 (refused
            // outside continuous trading hours, or once the index reached the level by itself).
            // At step 1100 the index trades 13% below its previous close (Level 2) if it can trade then.
            if (step == 1100) {
                venue.submit(NewOrder.limit("ix1", "IDX-B", "IDX", Side.BUY, 1, "87.00"));
                venue.submit(NewOrder.limit("ix2", "IDX-S", "IDX", Side.SELL, 1, "87.00"));
            }
            // The kill switch on p1 (cancelling its orders) and off again; p2 unblocked now and then.
            if (seed % 4 == 3 && step == 500) venue.block("p1", true);
            if (seed % 4 == 3 && step == 650) venue.unblock("p1");
            if (seed % 4 == 3 && (step == 1000 || step == 2000)) venue.unblock("p2");
            // p3 sends the same order three times in a row: the third is one duplicate too many.
            if (seed % 4 == 3 && (step == 400 || step == 1900)) {
                for (int copy = 0; copy < 3; copy++) {
                    venue.submit(NewOrder.limit("p3", "dup" + step + "-" + copy, "BBB", Side.BUY, 1, "50.0"));
                }
            }
            if (step == 700 || step == 2700) {
                try {
                    venue.marketWideHalt(step == 700 ? 1 : 3);
                } catch (IllegalStateException refused) {
                    // not in continuous trading hours
                }
            }
            List<String> mine = ids.computeIfAbsent(who, k -> new ArrayList<>());
            if (action >= 64 && action < 70 && !mine.isEmpty()) {
                // A mass quote of one entry: sides set, replaced, withdrawn (size 0), left alone (null),
                // sometimes crossed or off the lot, so rejections withdraw quotes too. Plain cancels and
                // replaces below may hit quote sides as well.
                String quoteId = "q" + nextId++;
                long lot = symbol.equals("AAA") ? 10 : 1;
                Long[] sizes = new Long[2];
                BigDecimal[] prices = new BigDecimal[2];
                for (int k = 0; k < 2; k++) {
                    int roll = random.nextInt(10);
                    sizes[k] = roll == 0 ? null : roll == 1 ? Long.valueOf(0) : (1 + random.nextInt(20)) * lot + (roll == 2 ? 1 : 0);
                    prices[k] = sizes[k] == null ? null : price(random, symbol);
                }
                if (prices[0] != null && prices[1] != null && random.nextInt(3) > 0 && prices[0].compareTo(prices[1]) > 0) {
                    BigDecimal swap = prices[0];
                    prices[0] = prices[1];
                    prices[1] = swap;
                }
                venue.quote(who, quoteId, List.of(new QuoteEntry(symbol, "e", prices[0], sizes[0], prices[1], sizes[1])),
                    random.nextInt(6) == 0);
                mine.add(quoteId + ":e:B");
                mine.add(quoteId + ":e:S");
            } else if (action < 70 || mine.isEmpty()) {
                String id = "o" + nextId++;
                mine.add(id);
                venue.submit(randomOrder(random, who, id, symbol));
            } else if (action < 82) {
                venue.cancel(who, mine.get(random.nextInt(mine.size())), "c" + nextId++);
            } else if (action < 96) {
                String target = mine.get(random.nextInt(mine.size()));
                String id = "r" + nextId++;
                mine.add(id);
                Long qty = random.nextBoolean() ? null : (long) (1 + random.nextInt(30)) * 10;
                BigDecimal price = random.nextBoolean() ? null : price(random, symbol);
                BigDecimal stop = random.nextInt(4) == 0 ? price(random, symbol) : null;
                venue.replace(who, target, id, qty, price, stop);
            } else if (venue.phase(symbol) == Phase.CONTINUOUS) {
                venue.halt(symbol);
            } else if (venue.phase(symbol) == Phase.HALTED && venue.marketWideHalt() == 0
                || (venue.phase(symbol) == Phase.VOLATILITY_INTERRUPTION && venue.interruptionEnds(symbol) == null)) {
                venue.resume(symbol);
            }
            if (check) {
                // After every command, a participant over its credit limit is blocked.
                for (String person : PEOPLE) {
                    RiskLimits risk = participantRisk(venue, person);
                    if (risk.creditLimit() != null && exposureOf(venue, executed, person).compareTo(risk.creditLimit()) > 0
                        && !blockedNow.contains(person)) {
                        breaches.add(person + " is over its credit limit but not blocked");
                    }
                }
                assertTrue(breaches.isEmpty(), "seed " + seed + " step " + step + ": " + breaches);
                // The top of book last published is the round-lot quote of the book as it is now.
                for (String quoted : SYMBOLS) {
                    Event.BookTop top = tops.get(quoted);
                    for (Side side : Side.values()) {
                        long[] quote = quoteOf(venue, quoted, side);
                        BigDecimal price = quote == null ? null : venue.depth(quoted, side).get((int) quote[0]).price();
                        BigDecimal shown = top == null ? null : side == Side.BUY ? top.bidPrice() : top.askPrice();
                        long size = top == null ? 0 : side == Side.BUY ? top.bidQty() : top.askQty();
                        assertTrue((price == null ? shown == null : shown != null && price.compareTo(shown) == 0)
                            && size == (quote == null ? 0 : quote[1]),
                            "seed " + seed + " step " + step + ": " + quoted + " " + side + " quote " + price + " x "
                                + (quote == null ? 0 : quote[1]) + " but published " + top + " " + venue.depth(quoted, side));
                    }
                }
                // At most one working quote per participant, instrument and side.
                java.util.Set<String> quoted = new java.util.HashSet<>();
                for (OrderView order : venue.orders()) {
                    if (venue.isQuote(order.orderId()) && (order.status() == OrderStatus.NEW || order.status() == OrderStatus.PARTIALLY_FILLED)
                        && !quoted.add(order.participant() + " " + order.symbol() + " " + order.side())) {
                        fail("seed " + seed + " step " + step + ": two working quotes for " + order.participant() + " "
                            + order.symbol() + " " + order.side());
                    }
                }
                checkInvariants(venue, seed, step, tally, stops, extendedTrades);
                if (step % 100 == 0) checkPrices(venue, standing, extendedTrades, today[0], "seed " + seed + " step " + step);
            }
        }
        venue.advanceTo(LocalTime.of(17, 0));
        if (check) {
            List<QuoteResult> quoteResults = venue.events().stream().filter(e -> e instanceof Event.QuoteAcknowledged)
                .flatMap(e -> ((Event.QuoteAcknowledged) e).entries().stream()).toList();
            assertTrue(quoteResults.stream().anyMatch(QuoteResult::accepted) && quoteResults.stream().anyMatch(r -> !r.accepted()),
                "seed " + seed + ": quotes both accepted and rejected");
            checkInvariants(venue, seed, -1, tally, stops, extendedTrades);
            checkPrices(venue, standing, extendedTrades, today[0], "seed " + seed + " at the end");
        }
        return venue.events();
    }

    private static RiskLimits participantRisk(Venue venue, String id) {
        return venue.config().participants().stream().filter(p -> p.id().equals(id)).findFirst()
            .map(Participant::risk).orElse(RiskLimits.NONE);
    }

    /** Open orders (booked price times leaves) plus today's executions, worked out apart from the venue's own sum. */
    private static BigDecimal exposureOf(Venue venue, Map<String, BigDecimal> executed, String participant) {
        BigDecimal total = executed.getOrDefault(participant, BigDecimal.ZERO);
        for (OrderView order : venue.orders()) {
            if (order.participant().equals(participant) && !order.status().isDone() && order.price() != null) {
                total = total.add(order.price().multiply(BigDecimal.valueOf(order.leavesQty())));
            }
        }
        return total;
    }

    private static NewOrder randomOrder(Random random, String who, String id, String symbol) {
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long qty = (long) (1 + random.nextInt(30)) * (symbol.equals("AAA") ? 10 : 1);
        if (random.nextInt(20) == 0) qty += 1; // occasionally off-lot, to exercise rejects
        int kind = random.nextInt(100);
        TimeInForce tif = kind < 60 ? TimeInForce.DAY
            : kind < 70 ? TimeInForce.GTC
            : kind < 78 ? TimeInForce.IOC
            : kind < 84 ? TimeInForce.FOK
            : kind < 89 ? TimeInForce.AT_THE_CLOSE
            : kind < 95 ? TimeInForce.GTD
            : TimeInForce.AT_THE_OPEN;
        // Random expire times across the day: some already past (rejected), some after the close.
        java.time.LocalTime expire = tif == TimeInForce.GTD
            ? java.time.LocalTime.of(8, 0).plusSeconds(random.nextInt(10 * 3600)) : null;
        // Some expire on a given day (1 to 3; the run has two), some at the end of that day's session.
        Integer expireDay = tif == TimeInForce.GTD && random.nextInt(3) == 0 ? 1 + random.nextInt(3) : null;
        if (expireDay != null && random.nextBoolean()) expire = null;
        boolean market = random.nextInt(10) == 0;
        long lot = symbol.equals("AAA") ? 10 : 1;
        // Some resting limit orders are icebergs with a random peak smaller than the order.
        long display = !market && (tif == TimeInForce.DAY || tif == TimeInForce.GTC) && qty > lot && qty % lot == 0
            && random.nextInt(5) == 0 ? lot * (1 + random.nextInt((int) (qty / lot) - 1)) : 0;
        // Some orders are stops; a few with an unsupported time in force, to exercise the rejects.
        boolean stop = random.nextInt(10) == 0;
        OrderType type = stop ? (market ? OrderType.STOP : OrderType.STOP_LIMIT) : market ? OrderType.MARKET : OrderType.LIMIT;
        // Every other IOC needs at least half its quantity on arrival (chosen without a random draw,
        // so the rest of the stream stays as it was).
        long minQty = tif == TimeInForce.IOC && !stop && qty % lot == 0 && id.hashCode() % 2 == 0
            ? lot * ((qty / lot + 1) / 2) : 0;
        // A fifth of resting limit orders are post-only, again without a random draw.
        boolean postOnly = type == OrderType.LIMIT && Math.floorMod(id.hashCode(), 5) == 0
            && (tif == TimeInForce.DAY || tif == TimeInForce.GTC || tif == TimeInForce.GTD);
        // A third of sells are marked short or short exempt (not p4's: its position check is for long sales).
        ShortSale mark = side != Side.SELL || who.equals("p4") ? null : switch (Math.floorMod(id.hashCode() / 5, 6)) {
            case 0 -> ShortSale.SHORT;
            case 1 -> ShortSale.SHORT_EXEMPT;
            default -> null;
        };
        BigDecimal price = market ? null : price(random, symbol);
        BigDecimal stopPrice = stop ? price(random, symbol) : null;
        // Some other limit orders are midpoint pegs, half of them without a limit (no random draw either).
        if (type == OrderType.LIMIT && !postOnly && display == 0 && Math.floorMod(id.hashCode() / 7, 6) == 0
            && (tif == TimeInForce.DAY || tif == TimeInForce.IOC || tif == TimeInForce.FOK || tif == TimeInForce.GTC)) {
            type = OrderType.MIDPOINT_PEG; // GTC ones are rejected
            if (Math.floorMod(id.hashCode() / 3, 2) == 0) price = null;
        }
        // Some other limit orders are hidden (no random draw); IOC, FOK and auction-only ones are rejected.
        boolean hidden = type == OrderType.LIMIT && display == 0 && Math.floorMod(id.hashCode() / 11, 7) == 0;
        NewOrder order = new NewOrder(who, id, symbol, side, type, tif, qty, price, null, display, expire, stopPrice, expireDay, minQty,
            postOnly, mark, hidden);
        // Half the other limit orders are eligible for extended hours (no random draw), but not auction-only ones.
        return type == OrderType.LIMIT && tif != TimeInForce.AT_THE_OPEN && tif != TimeInForce.AT_THE_CLOSE
            && Math.floorMod(id.hashCode() / 13, 2) == 0 ? order.withExtendedHours() : order;
    }

    /**
     * The round-lot quote, worked out apart from the venue: the least aggressive displayed price at
     * which the displayed quantity at and better than it adds up to a round lot; null if none.
     */
    private static BigDecimal quote(Venue venue, String symbol, Side side) {
        long[] quote = quoteOf(venue, symbol, side);
        return quote == null ? null : venue.depth(symbol, side).get((int) quote[0]).price();
    }

    /** The quote's level index and size (rounded down to round lots), or null. */
    private static long[] quoteOf(Venue venue, String symbol, Side side) {
        long roundLot = instrument(symbol).roundLot();
        long total = 0;
        List<BookLevel> levels = venue.depth(symbol, side);
        for (int i = 0; i < levels.size(); i++) {
            total += levels.get(i).quantity();
            if (total >= roundLot) return new long[] {i, total / roundLot * roundLot};
        }
        return null;
    }

    private static Instrument instrument(String symbol) {
        return symbol.equals("AAA") ? AAA : symbol.equals("BBB") ? BBB : symbol.equals("IDX") ? IDX : CCC;
    }

    /** Index in the tally of p4's busted buys of the symbol. */
    private static int bustedBuys(String symbol) {
        return symbol.equals("AAA") ? 3 : symbol.equals("BBB") ? 4 : 6;
    }

    private static BigDecimal price(Random random, String symbol) {
        if (symbol.equals("CCC")) {
            // 18.60 to 21.20: inside and outside the bands around 20.00, 19.00 to 21.00.
            return new BigDecimal("18.60").add(new BigDecimal("0.20").multiply(BigDecimal.valueOf(random.nextInt(14))));
        }
        if (symbol.equals("AAA")) {
            // Both of AAA's bands: 9.900 to 9.995 in 0.005, 10.00 to 10.09 in 0.01.
            int n = random.nextInt(30);
            return n < 20 ? new BigDecimal("9.900").add(new BigDecimal("0.005").multiply(BigDecimal.valueOf(n)))
                : new BigDecimal("10.00").add(new BigDecimal("0.01").multiply(BigDecimal.valueOf(n - 20)));
        }
        return new BigDecimal("50").add(new BigDecimal("0.5").multiply(BigDecimal.valueOf(random.nextInt(9))));
    }

    /** A trade not busted, at its current (possibly corrected) price. */
    private record TradeAt(String symbol, BigDecimal price, long quantity, long buyOrderId, long sellOrderId, int day) {
        TradeAt at(BigDecimal newPrice) {
            return new TradeAt(symbol, newPrice, quantity, buyOrderId, sellOrderId, day);
        }
    }

    /** VWAP and every order's average price agree with the standing trades at their current prices. */
    private static void checkPrices(Venue venue, Map<Long, TradeAt> standing, Set<Long> volumeOnly, int today, String where) {
        Map<String, BigDecimal> notional = new HashMap<>();
        Map<String, Long> volume = new HashMap<>();
        Map<Long, BigDecimal> orderNotional = new HashMap<>();
        Map<Long, Long> orderQty = new HashMap<>();
        for (TradeAt trade : standing.values()) {
            BigDecimal value = trade.price().multiply(BigDecimal.valueOf(trade.quantity()));
            if (trade.day() == today) {
                notional.merge(trade.symbol(), value, BigDecimal::add);
                volume.merge(trade.symbol(), trade.quantity(), Long::sum);
            }
            for (long order : new long[] {trade.buyOrderId(), trade.sellOrderId()}) {
                orderNotional.merge(order, value, BigDecimal::add);
                orderQty.merge(order, trade.quantity(), Long::sum);
            }
        }
        for (String symbol : SYMBOLS) {
            InstrumentStats stats = venue.stats(symbol);
            if (stats.volume() == 0) continue;
            BigDecimal expected = notional.get(symbol).divide(BigDecimal.valueOf(volume.get(symbol)), 20, java.math.RoundingMode.HALF_EVEN);
            assertTrue(expected.subtract(stats.vwap()).abs().compareTo(new BigDecimal("0.0001")) <= 0,
                where + ": VWAP of " + symbol + " " + stats.vwap() + " but trades give " + expected);
            // High, low and last come from last-sale eligible trades only: not odd lots or extended hours.
            BigDecimal high = null;
            BigDecimal low = null;
            BigDecimal last = null;
            long lastId = -1;
            for (Map.Entry<Long, TradeAt> entry : standing.entrySet()) {
                TradeAt trade = entry.getValue();
                if (trade.day() != today || !trade.symbol().equals(symbol) || volumeOnly.contains(entry.getKey())) continue;
                high = high == null || trade.price().compareTo(high) > 0 ? trade.price() : high;
                low = low == null || trade.price().compareTo(low) < 0 ? trade.price() : low;
                if (entry.getKey() > lastId) {
                    lastId = entry.getKey();
                    last = trade.price();
                }
            }
            for (BigDecimal[] pair : new BigDecimal[][] {{high, stats.high()}, {low, stats.low()}, {last, stats.last()}}) {
                assertTrue(pair[0] == null ? pair[1] == null : pair[1] != null && pair[0].compareTo(pair[1]) == 0,
                    where + ": " + symbol + " high/low/last " + stats.high() + "/" + stats.low() + "/" + stats.last()
                        + " but last-sale eligible trades give " + high + "/" + low + "/" + last);
            }
        }
        orderQty.forEach((orderId, qty) -> {
            OrderView order = venue.order(orderId);
            assertEquals(qty.longValue(), order.cumQty(), where + ": cumQty of " + order);
            BigDecimal expected = orderNotional.get(orderId).divide(BigDecimal.valueOf(qty), 20, java.math.RoundingMode.HALF_EVEN);
            assertTrue(expected.subtract(order.avgPrice()).abs().compareTo(new BigDecimal("0.0001")) <= 0,
                where + ": average price of " + order + " but its trades give " + expected);
        });
    }

    private static void checkInvariants(Venue venue, long seed, int step, long[] tally, Map<Long, BigDecimal[]> stops,
                                        Set<Long> extendedTrades) {
        String where = "seed " + seed + " step " + step;
        venue.verifyBooks();
        for (String symbol : SYMBOLS) {
            if (venue.phase(symbol).isContinuous() || venue.phase(symbol) == Phase.CLOSED) {
                List<BookLevel> bids = venue.depth(symbol, Side.BUY);
                List<BookLevel> asks = venue.depth(symbol, Side.SELL);
                // After a Level 3 halt there is no closing auction: orders that crossed during the halt
                // stay crossed until the next day's opening auction.
                boolean noClosingAuction = venue.phase(symbol) == Phase.CLOSED && venue.marketWideHalt() == 3;
                if (!noClosingAuction && !bids.isEmpty() && !asks.isEmpty() && bids.get(0).price().compareTo(asks.get(0).price()) >= 0) {
                    fail(where + ": crossed " + symbol + " book " + bids.get(0) + " / " + asks.get(0));
                }
                assertEquals(0, venue.marketQuantity(symbol, Side.BUY) + venue.marketQuantity(symbol, Side.SELL),
                    where + ": market orders resting outside a call phase");
            }
            long net = 0;
            for (Map<String, Long> held : venue.allPositions().values()) net += held.getOrDefault(symbol, 0L);
            long initial = symbol.equals("AAA") ? 500 : symbol.equals("BBB") ? 50 : 0;
            assertEquals(initial, net, where + ": positions in " + symbol + " must net to the initial holdings");
        }
        boolean fullCheck = step % 25 == 0 || step < 0; // order snapshots are costly; sample them
        if (fullCheck) {
            // Hidden orders are never displayed: a price level only shows if a displayed order works there.
            List<OrderView> all = venue.orders();
            for (OrderView hidden : all) {
                if (!hidden.hidden() || hidden.status().isDone()) continue;
                long shown = 0;
                for (OrderView other : all) {
                    if (!other.hidden() && other.orderType() != OrderType.MIDPOINT_PEG && !other.status().isDone()
                        && other.symbol().equals(hidden.symbol()) && other.side() == hidden.side()
                        && other.price() != null && other.price().compareTo(hidden.price()) == 0) {
                        shown += other.leavesQty();
                    }
                }
                long limit = shown;
                venue.depth(hidden.symbol(), hidden.side()).stream()
                    .filter(level -> level.price().compareTo(hidden.price()) == 0)
                    .forEach(level -> assertTrue(level.quantity() <= limit,
                        where + ": hidden order displayed: " + level + " with " + limit + " displayable " + hidden));
            }
        }
        for (OrderView order : fullCheck ? venue.orders() : List.<OrderView>of()) {
            if (order.shortSale() == ShortSale.SHORT && !order.status().isDone() && order.price() != null
                && venue.shortSalesRestricted(order.symbol()) && venue.phase(order.symbol()).isContinuous()
                && order.triggered() != Boolean.FALSE && !order.held()) { // not off the book
                BigDecimal bid = quote(venue, order.symbol(), Side.BUY);
                assertTrue(bid == null || order.price().compareTo(bid) > 0,
                    where + ": short sale resting at or below the bid " + bid + " under the price test " + order);
            }
            Instrument instrument = instrument(order.symbol());
            for (BigDecimal price : java.util.Arrays.asList(order.orderType() == OrderType.MIDPOINT_PEG ? order.pegLimit() : order.price(),
                order.stopPrice())) {
                // On the grid, with the decimals of the price's own band.
                assertTrue(price == null || instrument.isOnTick(price) && price.scale() == instrument.normalise(price).scale(),
                    where + ": price " + price + " off the tick grid " + order);
            }
            if (order.orderType() == OrderType.MIDPOINT_PEG && !order.status().isDone()) {
                assertEquals(Phase.CONTINUOUS, venue.phase(order.symbol()), where + ": midpoint peg working outside continuous trading " + order);
                BigDecimal bid = quote(venue, order.symbol(), Side.BUY);
                BigDecimal ask = quote(venue, order.symbol(), Side.SELL);
                BigDecimal expected = null;
                if (bid != null && ask != null) {
                    BigDecimal mid = bid.add(ask).divide(BigDecimal.valueOf(2));
                    BigDecimal limit = order.pegLimit();
                    expected = limit == null ? mid : order.side() == Side.BUY ? limit.min(mid) : limit.max(mid);
                    Event.PriceBand band = venue.priceBand(order.symbol());
                    if (band != null) expected = order.side() == Side.BUY ? expected.min(band.upper()) : expected.max(band.lower());
                }
                assertTrue(expected == null ? order.price() == null : order.price() != null && order.price().compareTo(expected) == 0,
                    where + ": midpoint peg at " + order.price() + ", expected " + expected + " (" + bid + " / " + ask + ") " + order);
            }
            // Under Limit Up-Limit Down, a working order in the book is inside the bands: a buy at most the
            // upper band, a sell at least the lower one (stops waiting and orders held for the close are off the book).
            Event.PriceBand band = venue.priceBand(order.symbol());
            if (band != null && !order.status().isDone() && order.price() != null && order.triggered() != Boolean.FALSE
                && order.timeInForce() != TimeInForce.AT_THE_CLOSE) {
                assertTrue(order.side() == Side.BUY ? order.price().compareTo(band.upper()) <= 0
                    : order.price().compareTo(band.lower()) >= 0, where + ": order outside the price band " + band + " " + order);
            }
            // In an extended-hours session regular-hours orders wait off the book; otherwise only
            // at-the-close orders do (and, while closed, orders held from the last extended session).
            Phase phase = venue.phase(order.symbol());
            if (!order.status().isDone() && order.triggered() != Boolean.FALSE) {
                if (phase.isExtended()) {
                    assertEquals(!order.extendedHours(), order.held(), where + ": in " + phase + " " + order);
                } else if (phase != Phase.CLOSED && order.held()) {
                    assertEquals(TimeInForce.AT_THE_CLOSE, order.timeInForce(), where + ": held in " + phase + " " + order);
                }
            }
            if (order.minQty() != null && order.bustedQty() == 0 && order.cumQty() > 0) {
                assertTrue(order.cumQty() >= order.minQty(), where + ": traded less than its minimum " + order);
            }
            if (order.status().isDone()) {
                assertEquals(0, order.leavesQty(), where + ": done order with leaves " + order);
            } else {
                assertEquals(order.quantity(), order.cumQty() + order.leavesQty() + order.bustedQty(), where + ": " + order);
            }
            assertTrue(order.cumQty() >= 0 && order.cumQty() <= order.quantity(), where + ": overfilled " + order);
            if (order.expireDay() != null && !order.status().isDone()) {
                boolean due = order.expireDay() < venue.day() || order.expireDay() == venue.day()
                    && (order.expireTime() == null ? venue.phase(order.symbol()) == Phase.CLOSED
                        && venue.now().isAfter(venue.schedule().open()) // closed for the day, not before a pre-market
                        : !venue.now().isBefore(order.expireTime()));
                assertFalse(due, where + ": GTD order working past its expiry on day " + venue.day() + " " + order);
            }
        }

        for (Event event : venue.eventsAfter(tally[0])) {
            assertEquals(tally[0] + 1, event.seq(), where + ": sequence gap");
            tally[0] = event.seq();
            if (event instanceof Event.Fill fill) tally[1] += fill.quantity();
            if (event instanceof Event.FillBusted busted) {
                tally[1] -= busted.quantity();
                if (busted.participant().equals("p4") && busted.side() == Side.BUY) {
                    tally[bustedBuys(busted.symbol())] += busted.quantity();
                }
            }
            if (event instanceof Event.TradeBusted busted) {
                tally[2] -= busted.quantity();
                tally[5] -= busted.quantity();
            }
            if (event instanceof Event.DayStarted) tally[5] = 0;
            if (event instanceof Event.Trade trade) {
                tally[2] += trade.quantity();
                tally[5] += trade.quantity();
                assertTrue(trade.quantity() > 0, where + ": zero-quantity trade " + trade);
                // Post-only orders only ever trade passively, and never in an auction.
                boolean buyPostOnly = venue.order(trade.buyOrderId()).postOnly();
                boolean sellPostOnly = venue.order(trade.sellOrderId()).postOnly();
                if (trade.auction() != null ? buyPostOnly || sellPostOnly
                    : trade.aggressor() == Side.BUY ? buyPostOnly : sellPostOnly) {
                    fail(where + ": post-only order traded actively " + trade);
                }
                if (trade.auction() != null && (venue.order(trade.buyOrderId()).orderType() == OrderType.MIDPOINT_PEG
                    || venue.order(trade.sellOrderId()).orderType() == OrderType.MIDPOINT_PEG)) {
                    fail(where + ": midpoint peg traded in an auction " + trade);
                }
            }
            // Track every waiting stop's trade range since entry; none may still wait once a trade reached it.
            if (event instanceof Event.OrderAccepted accepted && accepted.stopPrice() != null) {
                stops.put(accepted.orderId(), new BigDecimal[] {accepted.stopPrice(), null, null});
            }
            if (event instanceof Event.OrderReplaced replaced && stops.containsKey(replaced.orderId())) {
                // A new stop price counts trades from the amend on.
                stops.put(replaced.orderId(), new BigDecimal[] {venue.order(replaced.orderId()).stopPrice(), null, null});
            }
            if (event instanceof Event.Trade trade && !extendedTrades.contains(trade.tradeId())) {
                for (Map.Entry<Long, BigDecimal[]> entry : stops.entrySet()) {
                    if (!venue.order(entry.getKey()).symbol().equals(trade.symbol())) continue;
                    BigDecimal[] range = entry.getValue();
                    range[1] = range[1] == null || trade.price().compareTo(range[1]) > 0 ? trade.price() : range[1];
                    range[2] = range[2] == null || trade.price().compareTo(range[2]) < 0 ? trade.price() : range[2];
                }
            }
            if (event instanceof Event.DayStarted) {
                // The closing auction's trades trigger nothing; a new day starts with no trade range.
                for (BigDecimal[] range : stops.values()) {
                    range[1] = null;
                    range[2] = null;
                }
            }
            if (event instanceof Event.OrderTriggered triggered) stops.remove(triggered.orderId());
            if (event instanceof Event.OrderCancelled cancelled) stops.remove(cancelled.orderId());
            if (event instanceof Event.OrderCancelled cancelled && cancelled.cumQty() > 0
                && venue.order(cancelled.orderId()).timeInForce() == TimeInForce.FOK) {
                fail(where + ": fill-or-kill order partly filled " + cancelled);
            }
        }
        // Position checks keep p4 from going short, except by the buys the venue busted afterwards
        // (counted above, including a bust in this very step).
        venue.positions("p4").forEach((symbol, qty) -> assertTrue(qty >= -tally[bustedBuys(symbol)],
            where + ": p4 short " + symbol + " " + qty));
        for (Map.Entry<Long, BigDecimal[]> entry : stops.entrySet()) {
            OrderView stop = venue.order(entry.getKey());
            BigDecimal[] range = entry.getValue();
            if (venue.phase(stop.symbol()) == Phase.CLOSED || range[1] == null || stop.status().isDone()) continue;
            boolean reached = stop.side() == Side.BUY ? range[1].compareTo(stop.stopPrice()) >= 0
                : range[2].compareTo(stop.stopPrice()) <= 0;
            if (reached && Boolean.FALSE.equals(stop.triggered())) {
                fail(where + ": stop still waiting although trades reached it " + stop);
            }
        }
        long filled = tally[1];
        long traded = tally[2];
        assertEquals(2 * traded, filled, where + ": every trade not busted has exactly two fills");
        assertEquals(tally[5], venue.stats("AAA").volume() + venue.stats("BBB").volume() + venue.stats("CCC").volume()
            + venue.stats("IDX").volume(),
            where + ": today's volume, without busted trades");
    }
}
