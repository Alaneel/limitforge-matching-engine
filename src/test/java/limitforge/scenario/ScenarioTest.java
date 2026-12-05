package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.OrderView;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class ScenarioTest {
    private static final String HEADER = """
        name: t
        venue: {start: "10:00:00", open: "09:30:00"}
        instruments:
          - {symbol: XYZ, tick: "0.01", lot: 1, currency: USD}
        steps:
        """;

    private static ScenarioRunner.Result run(String steps) {
        return ScenarioRunner.run(ScenarioParser.parse(HEADER + steps, null));
    }

    @TestFactory
    Stream<DynamicTest> everyExampleScenarioPasses() throws IOException {
        List<Path> files;
        try (Stream<Path> listing = Files.list(Path.of("examples"))) {
            files = listing.filter(p -> p.toString().endsWith(".yaml")).sorted().toList();
        }
        assertTrue(files.size() >= 6, "examples/ should hold the example scenarios");
        return files.stream().map(file -> DynamicTest.dynamicTest(file.getFileName().toString(), () -> {
            ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(file));
            assertNull(result.error(), result.error());
            assertTrue(result.passed(), () -> result.failures().stream().map(ScenarioRunner.Failure::headline).toList().toString());
            assertTrue(result.expectations() > 0, "an example without expectations proves nothing");
        }));
    }

    @Test
    void failuresNameTheStepAndExplainTheOrder() {
        ScenarioRunner.Result result = run("""
              - sell: {id: S1, by: A, symbol: XYZ, qty: 100, price: "10.00"}
              - buy:  {id: B1, by: B, symbol: XYZ, qty: 100, price: "9.99"}
              - expect: {orders: {B1: FILLED}}
            """);
        assertFalse(result.passed());
        ScenarioRunner.Failure failure = result.failures().get(0);
        assertEquals(3, failure.step());
        assertEquals("orders.B1.status", failure.path());
        assertEquals("expected FILLED, got NEW", failure.message());
        String why = String.join("\n", failure.explanation());
        assertTrue(why.contains("best offer 10.00"), why);
    }

    @Test
    void eventExpectationsOnlySeeEventsSinceThePreviousExpect() {
        ScenarioRunner.Result result = run("""
              - sell: {id: S1, by: A, symbol: XYZ, qty: 100, price: "10.00"}
              - buy:  {id: B1, by: B, symbol: XYZ, qty: 40, price: "10.00"}
              - expect: {trades: [{qty: 40}]}
              - buy:  {id: B2, by: B, symbol: XYZ, qty: 10, price: "10.00"}
              - expect: {trades: [{qty: 10}]}
            """);
        assertTrue(result.passed(), result.failures().toString());
    }

    @Test
    void unknownKeysAndBadValuesAreReportedWithTheirLocation() {
        ScenarioException typo = assertThrows(ScenarioException.class, () -> run("""
              - buy: {id: B1, by: B, symbol: XYZ, quantity: 10, price: "10.00"}
            """));
        assertTrue(typo.getMessage().contains("quantity"), typo.getMessage());
        assertTrue(typo.getMessage().contains("step 1"), typo.getMessage());

        assertTrue(run("""
              - at: 10:05:00
              - expect: {phase: CONTINUOUS}
            """).passed(), "unquoted times are read as times");
        ScenarioException notATime = assertThrows(ScenarioException.class, () -> run("""
              - at: 25
            """));
        assertTrue(notATime.getMessage().contains("\"09:30:00\""), notATime.getMessage());

        ScenarioException unknownExpectation = assertThrows(ScenarioException.class, () -> run("""
              - expect: {fills: []}
            """));
        assertTrue(unknownExpectation.getMessage().contains("fills"), unknownExpectation.getMessage());

        for (String currency : new String[] {"\"\"", "usd", "DOLLAR"}) {
            ScenarioException badCurrency = assertThrows(ScenarioException.class, () -> ScenarioParser.parse("""
                name: bad currency
                instruments:
                  - {symbol: XYZ, currency: %s}
                steps: []
                """.formatted(currency), null), currency);
            assertTrue(badCurrency.getMessage().contains("ISO 4217"), badCurrency.getMessage());
        }
    }

    @Test
    void writtenScenariosReadBackToTheSameEvents() {
        for (String file : List.of("examples/amend-and-priority.yaml", "examples/message-throttle.yaml",
            "examples/volatility-interruption.yaml", "examples/stop-orders.yaml", "examples/trade-bust.yaml", "examples/multi-day.yaml",
            "examples/price-protection.yaml", "examples/risk-controls.yaml", "examples/odd-lots.yaml")) {
            Scenario original = ScenarioParser.parse(Path.of(file));
            String written = ScenarioWriter.write(original.name(), original.description(), original.config(), original.steps());
            Scenario reread = ScenarioParser.parse(written, null);
            List<String> before = ScenarioRunner.run(original).venue().events().stream().map(ScenarioTest::text).toList();
            List<String> after = ScenarioRunner.run(reread).venue().events().stream().map(ScenarioTest::text).toList();
            assertEquals(before, after, file);
            assertTrue(ScenarioRunner.run(reread).passed(), file + ": expectations survive the round trip");
        }
        for (String preset : List.of("NASDAQ", "NYSE", "CBOE")) {
            Scenario original = ScenarioParser.parse("""
                venue: {priceProtection: %s}
                instruments: [{symbol: XYZ, reference: "50.00"}]
                steps: []
                """.formatted(preset), null);
            Scenario reread = ScenarioParser.parse(ScenarioWriter.write("p", null, original.config(), original.steps()), null);
            assertEquals(original.config().priceProtection(), reread.config().priceProtection(), preset);
        }
    }

    @Test
    void explanationsOnlyMentionAuctionsTheOrderTookPartIn() {
        String text = """
            name: t
            venue: {start: "09:00:00", open: "09:30:00"}
            instruments: [{symbol: XYZ, reference: "10.00"}]
            steps:
              - buy: {id: B1, by: A, qty: 100, price: "10.00"}
              - sell: {id: S1, by: B, qty: 200, price: "10.00"}
              - buy: {id: MOC1, by: C, qty: 50, price: "10.50", tif: ATC}
              - {at: "09:30:00", buy: {id: LATE, by: D, qty: 30, price: "9.00"}}
              - buy: {id: LATE2, by: D, qty: 30, price: "10.00"}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(text, null));
        String late = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "LATE")));
        assertFalse(late.contains("auction"), late);
        String late2 = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "LATE2")));
        assertFalse(late2.contains("auction"), late2);
        assertTrue(late2.contains("on arrival against the book"), late2);
        String moc = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "MOC1")));
        assertTrue(moc.contains("wait, hidden, for the closing call"), moc);
        assertFalse(moc.contains("needs:"), moc);
    }

    @Test
    void indicationIsNoneOnceTheBookStopsCrossing() {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse("""
            name: t
            venue: {start: "09:00:00"}
            instruments: [{symbol: XYZ, reference: "10.00"}]
            steps:
              - buy: {id: B1, by: A, qty: 100, price: "10.00"}
              - sell: {id: S1, by: B, qty: 100, price: "10.00"}
              - expect: {indication: {price: "10.00", paired: 100}}
              - cancel: {id: S1, by: B}
              - expect: {indication: none}
            """, null));
        assertTrue(result.passed(), result.failures().toString());
    }

    @Test
    void enumValuesMatchLooselyButIdsMatchExactly() {
        ScenarioRunner.Result loose = run("""
              - sell: {id: S1, by: MM_A, symbol: XYZ, qty: 100, price: "10.00"}
              - buy:  {id: B1, by: B, symbol: XYZ, qty: 40, price: "10.00"}
              - expect:
                  orders: {S1: {status: partially filled, type: limit, side: sell}}
                  trades: [{seller: MM_A}]
            """);
        assertTrue(loose.passed(), loose.failures().toString());
        ScenarioRunner.Result strict = run("""
              - sell: {id: S1, by: MM_A, symbol: XYZ, qty: 100, price: "10.00"}
              - buy:  {id: B1, by: B, symbol: XYZ, qty: 40, price: "10.00"}
              - expect: {trades: [{seller: mm-a}]}
            """);
        assertFalse(strict.passed(), "a different participant name must not match");
    }

    @Test
    void malformedSectionsAreInvalidNotCrashes() {
        ScenarioException e = assertThrows(ScenarioException.class, () -> ScenarioParser.parse("""
            name: t
            instruments: [XYZ]
            participants: {id: A}
            steps: []
            """, null));
        assertTrue(e.getMessage().contains("participants"), e.getMessage());
    }

    @Test
    void quantitiesLargeEnoughToOverflowAreRejected() {
        ScenarioRunner.Result result = run("""
              - buy: {id: B1, by: A, symbol: XYZ, qty: 5000000000000000000, price: "10.00"}
              - expect: {rejects: [{id: B1, code: INVALID_QUANTITY}]}
            """);
        assertTrue(result.passed(), result.failures().toString());
    }

    @Test
    void anStpGroupNeedsAModeToPreventSelfTrades() {
        String venue = """
            name: t
            venue: {start: "10:00:00", open: "09:30:00", stp: %s}
            instruments: [XYZ]
            participants: [{id: D1, stpGroup: FIRM}, {id: D2, stpGroup: FIRM}]
            steps:
              - sell: {id: S1, by: D1, qty: 100, price: "10.00"}
              - buy:  {id: B1, by: D2, qty: 100, price: "10.00"}
              - expect: {trades: %s}
            """;
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(venue.formatted("NONE", "[{qty: 100}]"), null)).passed());
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(venue.formatted("CANCEL_TAKER", "[]"), null)).passed());
    }

    @Test
    void aTickTableSetsTheTickByPrice() {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, ticks: {"0": "0.0001", "1.00": "0.01"}, reference: "1.00"}]
            steps:
              - buy: {id: B1, by: MM, qty: 100, price: "0.9999"}
              - sell: {id: S1, by: MM, qty: 100, price: "1"}
              - buy: {id: BAD, by: FUND, qty: 100, price: "1.005"}
              - sell: {id: STOP, by: FUND, qty: 100, stop: "0.99985"}
              - sell: {id: S2, by: MM, qty: 100, price: "1.01"}
              - cancel: {id: S1, by: MM}
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG}
            """, null));
        assertTrue(result.error() == null, result.error());
        limitforge.core.Venue venue = result.venue();
        // Each price is written with the decimals of its own band.
        assertEquals("0.9999", venue.order("MM", "B1").price().toPlainString());
        assertEquals("1.00", venue.order("MM", "S1").price().toPlainString());
        // A midpoint across the band edge is exact: 0.9999 / 1.01 gives 1.00495.
        assertEquals("1.00495", venue.order("FUND", "PEG").price().toPlainString());
        List<String> rejects = venue.events().stream()
            .filter(e -> e instanceof limitforge.core.Event.OrderRejected)
            .map(e -> ((limitforge.core.Event.OrderRejected) e).text()).toList();
        assertEquals(List.of("Price 1.005 is not a multiple of the tick size 0.01 at 1.005",
            "Stop price 0.99985 is not a multiple of the tick size 0.0001 at 0.99985"), rejects);
        // Background quotes step across the band edge without leaving the grid.
        Scenario flow = ScenarioParser.parse("""
            venue: {start: "09:29:00", open: "09:30:00", closingCall: "10:25:00", close: "10:30:00"}
            instruments: [{symbol: XYZ, ticks: {"0": "0.0001", "1.00": "0.01"}, reference: "1.00"}]
            flows: [{symbol: XYZ, seed: 11, every: 1s, volatility: 3, spread: 4}]
            steps:
              - at: "10:30:00"
            """, null);
        limitforge.core.Venue flowing = ScenarioRunner.run(flow).venue();
        List<java.math.BigDecimal> quoted = flowing.events().stream()
            .map(e -> e instanceof Event.OrderAccepted a ? a.price() : e instanceof Event.OrderReplaced r ? r.price() : null)
            .filter(java.util.Objects::nonNull).toList();
        assertTrue(quoted.stream().anyMatch(p -> p.compareTo(java.math.BigDecimal.ONE) < 0), "quotes below 1.00");
        assertTrue(quoted.stream().anyMatch(p -> p.compareTo(java.math.BigDecimal.ONE) > 0), "quotes above 1.00");
        assertTrue(quoted.stream().allMatch(p -> p.scale() == (p.compareTo(java.math.BigDecimal.ONE) < 0 ? 4 : 2)), quoted.toString());
        assertTrue(flowing.events().stream().noneMatch(e -> e instanceof limitforge.core.Event.OrderRejected));
        assertTrue(flowing.events().stream().anyMatch(e -> e instanceof limitforge.core.Event.Trade));
    }

    private static final String FLOW = """
        name: flow
        venue: {start: "09:29:00", open: "09:30:00", closingCall: "09:40:00", close: "09:42:00"}
        instruments: [{symbol: XYZ, tick: "0.01", lot: 10, reference: "50.00", collarPercent: 5}]
        flows: [{symbol: XYZ, seed: %d, every: 10s}]
        steps:
        %s
        """;

    private static List<String> flowEvents(long seed, String steps) {
        Scenario scenario = ScenarioParser.parse(FLOW.formatted(seed, steps), null);
        return ScenarioRunner.run(scenario).venue().events().stream().map(ScenarioTest::text).toList();
    }

    @Test
    void backgroundFlowIsReproducibleAndSeeded() {
        String steps = """
              - at: "09:31:00"
              - buy: {id: B1, by: ME, qty: 100, price: "50.05"}
              - at: "09:45:00"
            """;
        List<String> first = flowEvents(7, steps);
        assertEquals(first, flowEvents(7, steps), "same seed, same events");
        assertFalse(first.equals(flowEvents(8, steps)), "another seed, another market");
        assertTrue(first.stream().anyMatch(e -> e.contains("\"type\":\"Trade\"") && e.contains("FLOW-TK-XYZ")));
        assertTrue(first.stream().anyMatch(e -> e.contains("\"type\":\"Trade\"") && e.contains("\"buyer\":\"ME\"")),
            "the test's own order trades with the flow");
        String last = first.get(first.size() - 1);
        assertTrue(last.contains("\"time\":\"09:42:00\""), "no flow after the close: " + last);
    }

    @Test
    void howTheClockIsAdvancedDoesNotChangeTheFlow() {
        List<String> oneJump = flowEvents(3, """
              - at: "09:38:00"
            """);
        List<String> manySteps = flowEvents(3, """
              - at: "09:29:59"
              - at: "09:30:00"
              - at: "09:33:07"
              - at: "09:33:10"
              - at: "09:38:00"
            """);
        assertEquals(oneJump, manySteps);
    }

    @Test
    void flowsSurviveWritingAndReading() {
        Scenario original = ScenarioParser.parse(FLOW.formatted(5, "  - at: \"09:35:00\""), null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("flows:"), written);
        Scenario reread = ScenarioParser.parse(written, null);
        assertEquals(ScenarioRunner.run(original).venue().events(), ScenarioRunner.run(reread).venue().events());
    }

    @Test
    void flowSettingsAreValidated() {
        ScenarioException bad = assertThrows(ScenarioException.class,
            () -> ScenarioParser.parse(FLOW.formatted(1, "").replace("every: 10s", "every: 10s, takers: 2"), null));
        assertTrue(bad.getMessage().contains("takers"), bad.getMessage());
        ScenarioException unknown = assertThrows(ScenarioException.class,
            () -> ScenarioParser.parse(FLOW.formatted(1, "").replace("every: 10s", "every: 10s, sped: 2"), null));
        assertTrue(unknown.getMessage().contains("sped"), unknown.getMessage());
    }

    @Test
    void icebergsSurviveWritingAndReading() {
        Scenario original = ScenarioParser.parse(java.nio.file.Path.of("examples/iceberg-orders.yaml"));
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("display: 100"), written);
        Scenario reread = ScenarioParser.parse(written, null);
        assertTrue(ScenarioRunner.run(reread).passed());
        assertEquals(ScenarioRunner.run(original).venue().events(), ScenarioRunner.run(reread).venue().events());
    }

    @Test
    void goodTillDateOrdersExpireTheSameHoweverTheClockMovesAndSurviveTheJournal() {
        Scenario original = ScenarioParser.parse(java.nio.file.Path.of("examples/good-till-date.yaml"));
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("expire: \"10:00:30\""), written);
        assertEquals(ScenarioRunner.run(original).venue().events(),
            ScenarioRunner.run(ScenarioParser.parse(written, null)).venue().events());

        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - buy: {id: G1, by: A, qty: 10, price: "49.90", tif: GTD, expire: "10:00:01.500"}
              - buy: {id: G2, by: A, qty: 10, price: "49.80", tif: GTD, expire: "10:00:01.500"}
              - buy: {id: G3, by: A, qty: 10, price: "49.70", tif: GTD, expire: "12:00:00"}
            %s
            """;
        String jump = "  - at: \"13:00:00\"";
        StringBuilder small = new StringBuilder();
        for (int minute = 1; minute <= 180; minute++) {
            small.append("  - at: \"").append(java.time.LocalTime.of(10, 0).plusMinutes(minute)).append(":00\"\n");
        }
        List<Event> oneJump = ScenarioRunner.run(ScenarioParser.parse(yaml.formatted(jump), null)).venue().events();
        List<Event> manySteps = ScenarioRunner.run(ScenarioParser.parse(yaml.formatted(small), null)).venue().events();
        assertEquals(oneJump, manySteps);
        List<String> expired = oneJump.stream().filter(e -> e instanceof Event.OrderCancelled)
            .map(e -> ((Event.OrderCancelled) e).clOrdId() + "@" + e.time()).toList();
        assertEquals(List.of("G1@10:00:01.500", "G2@10:00:01.500", "G3@12:00"), expired, "to the millisecond, in order id order");
    }

    @Test
    void anIcebergRepricedThroughTheSpreadRestsWithAFreshPeak() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", lot: 100, reference: "32.00"}]
            steps:
              - sell: {id: S, by: S, qty: 300, price: "32.10"}
              - buy: {id: A, by: A, qty: 1000, price: "32.00", display: 200}
              - amend: {id: A, by: A, price: "32.10"}         # trades 300, more than its peak
              - expect:
                  book: {bids: [["32.10", 200]]}
              - sell: {id: C, by: C, qty: 100, price: "32.10"}
              - expect:
                  trades: [{qty: 100, buyer: A, seller: C}]
                  orders: {C: FILLED}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), String.valueOf(result.failures()));
        assertTrue(result.venue().events().stream().noneMatch(e -> e instanceof Event.Trade t && t.quantity() == 0));
    }

    @Test
    void fillOrKillDoesNotCountHiddenQuantityBehindItsOwnOrder() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", lot: 100, reference: "32.00"}]
            steps:
              - sell: {id: X, by: X, qty: 300, price: "32.00", display: 100}
              - sell: {id: P1, by: P, qty: 100, price: "32.00"}
              - buy: {id: P2, by: P, qty: 300, price: "32.00", tif: FOK, stp: CANCEL_TAKER}
              - expect:
                  noTrades: true
                  orders: {P2: {status: CANCELLED, cum: 0}}
              # Without its own order in the way, the FOK reaches the hidden quantity and fills.
              - buy: {id: Q, by: Q, qty: 300, price: "32.00", tif: FOK}
              - expect:
                  orders: {Q: FILLED, X: {cum: 200}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), String.valueOf(result.failures()));
    }

    @Test
    void twoFlowsCannotShareAParticipant() {
        String yaml = """
            venue: {start: "09:31:00"}
            instruments:
              - {symbol: AAA, reference: "10.00"}
              - {symbol: BBB, reference: "20.00"}
            flows:
              - {symbol: AAA, maker: MM, taker: TK}
              - {symbol: BBB, maker: MM, taker: TK2}
            steps:
              - at: "09:35:00"
            """;
        ScenarioException shared = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(yaml, null));
        assertTrue(shared.getMessage().contains("MM"), shared.getMessage());
        ScenarioException sameSymbol = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
            yaml.replace("{symbol: BBB, maker: MM, taker: TK2}", "{symbol: AAA, seed: 2}")
                .replace("{symbol: AAA, maker: MM, taker: TK}", "{symbol: AAA}"), null));
        assertTrue(sameSymbol.getMessage().contains("FLOW-MM-AAA"), sameSymbol.getMessage());
    }

    @Test
    void anOpeningAuctionOutsideTheRangeIsExtendedByAnInterruption() {
        String yaml = """
            venue: {start: "09:00:00", open: "09:30:00"}
            instruments: [{symbol: AAA, reference: "50.00", dynamicRangePercent: 2, staticRangePercent: 10}]
            steps:
              - buy: {id: B1, by: X, qty: 100, price: "52.00", tif: OPG}
              - sell: {id: S1, by: Y, qty: 100, price: "52.00"}
              - at: "09:30:00"
              - expect:
                  events: [{type: VolatilityInterruption, auction: OPENING, range: DYNAMIC, endsAt: "09:32:00"}]
                  phase: VOLATILITY_INTERRUPTION
                  indication: {price: "52.00", paired: 100}
                  orders: {B1: NEW}                    # at-the-open orders wait for the extended auction
              - at: "09:32:00"
              - expect:
                  auction: {auction: OPENING, price: "52.00", volume: 100}
                  phase: CONTINUOUS
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures().toString());
        assertEquals(new java.math.BigDecimal("52.00"), result.venue().stats("AAA").openPrice());
    }

    @Test
    void atTheOpenOrdersBelongToTheOpeningAuctionEvenWhileItIsInterrupted() {
        String yaml = """
            venue: {start: "09:00:00", open: "09:30:00", closingCall: "17:30:00", close: "17:35:00"}
            instruments: [{symbol: XYZ, reference: "50.00", staticRangePercent: 5}]
            steps:
              - buy: {id: OPG, by: FUND, qty: 100, price: "60.00", tif: OPG}
              - sell: {id: S, by: MM, qty: 100, price: "55.00"}
              - at: "09:30:00"
              - sell: {id: OPG2, by: MM, qty: 100, price: "56.00", tif: OPG}   # still the opening auction
              - expect:
                  phase: VOLATILITY_INTERRUPTION
                  orders: {OPG2: NEW}
              # Extended at 09:32 (55.00 is outside 47.50 - 52.50), never resumed: the closing call takes
              # over and the opening auction's own orders end without trading.
              - at: "17:30:00"
              - expect:
                  phase: CLOSING_CALL
                  events:
                    - {type: OrderCancelled, clOrdId: OPG, reason: AUCTION_REMAINDER}
                    - {type: OrderCancelled, clOrdId: OPG2, reason: AUCTION_REMAINDER}
                  orders: {S: NEW}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures().toString());
    }

    @Test
    void flowsStopAtTheCloseEvenWhileTheClosingAuctionIsInterrupted() {
        String yaml = """
            venue: {start: "17:34:00", open: "09:30:00", closingCall: "17:30:00", close: "17:35:00"}
            instruments: [{symbol: XYZ, reference: "50.00", dynamicRangePercent: 2, staticRangePercent: 50}]
            flows: [{symbol: XYZ, seed: 7, every: 5s, levels: 1, spread: 2, volatility: 3, takers: 0}]
            steps:
              - buy: {id: B, by: FUND, qty: 1000, price: "55.00"}
              - sell: {id: S, by: MM, qty: 1000, price: "55.00"}
              - at: "17:35:00"
              - expect: {phase: VOLATILITY_INTERRUPTION}
              - at: "17:37:00"
              - expect: {phase: CLOSED}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures().toString());
        java.time.LocalTime close = java.time.LocalTime.of(17, 35);
        for (Event event : result.venue().events()) {
            boolean byFlow = (event instanceof Event.OrderAccepted e && e.participant().startsWith("FLOW-"))
                || (event instanceof Event.OrderReplaced r && r.participant().startsWith("FLOW-"));
            assertFalse(byFlow && !event.time().isBefore(close), "flow message at or after the close: " + event);
        }
        // The explanation of an at-the-close order in the interrupted closing auction does not call it hidden.
        String yaml2 = """
            venue: {start: "17:29:00", open: "09:30:00", closingCall: "17:30:00", close: "17:35:00"}
            instruments: [{symbol: XYZ, reference: "50.00", dynamicRangePercent: 2}]
            steps:
              - buy: {id: MOC, by: FUND, qty: 100, tif: MOC}
              - sell: {id: S, by: MM, qty: 100, price: "55.00"}
              - at: "17:35:00"
              - expect: {phase: VOLATILITY_INTERRUPTION, indication: {price: "55.00", paired: 100}}
            """;
        ScenarioRunner.Result interrupted = ScenarioRunner.run(ScenarioParser.parse(yaml2, null));
        assertTrue(interrupted.passed(), interrupted.failures().toString());
        String moc = String.join("\n", Explainer.explain(interrupted.venue(),
            Expectations.findOrder(interrupted.venue(), "MOC")));
        assertFalse(moc.contains("hidden"), moc);
    }

    @Test
    void aThrottledFlowMakerNeverLosesTrackOfItsQuotes() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            participants: [{id: FLOW-MM-XYZ, maxMessagesPerSecond: 4}]
            flows: [{symbol: XYZ, seed: 7, every: 5s, levels: 3, spread: 2, volatility: 3, takers: 0}]
            steps:
              - at: "10:05:00"
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.venue().events().stream().anyMatch(e -> e instanceof Event.OrderRejected r
            && r.code() == limitforge.core.RejectCode.THROTTLED), "the maker was throttled");
        assertEquals(3, result.venue().depth("XYZ", limitforge.core.Side.BUY).size());
        assertEquals(3, result.venue().depth("XYZ", limitforge.core.Side.SELL).size());
    }

    @Test
    void stopOrderEdgeCases() {
        String yaml = """
            venue: {start: "09:00:00", open: "09:30:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - buy: {id: STOP1, by: ALGO, qty: 10, stop: "60.00"}
              - sell: {id: SL1, by: ALGO, qty: 10, stop: "40.00", price: "45.00"}
              - buy: {id: B, by: MM, qty: 100, price: "50.00"}
              - sell: {id: S, by: MM2, qty: 150, price: "50.00"}
              - at: "09:30:00"
              - expect: {auction: {auction: OPENING, price: "50.00", volume: 100}, orders: {STOP1: {triggered: false}}}
              # A stop-only amend is visible in the events.
              - amend: {id: SL1, by: ALGO, stop: "41.00", as: SL2}
              - expect:
                  events: [{type: OrderReplaced, clOrdId: SL2, stopPrice: "41.00"}]
              # The trigger price is the trade that reached the stop, not the end of the sweep.
              - sell: {id: A1, by: MM, qty: 10, price: "50.10"}
              - sell: {id: A2, by: MM, qty: 10, price: "50.30"}
              - buy: {id: ST, by: ALGO, qty: 10, stop: "50.05", price: "51.00"}
              - buy: {id: SWEEP, by: FUND, qty: 70, price: "50.30"}
              - expect:
                  events: [{type: OrderTriggered, clOrdId: ST, tradePrice: "50.10"}]   # the sweep went on to 50.30
              # Once triggered, an amend that resends the unchanged stop price is accepted.
              - sell: {id: A3, by: MM, qty: 100, price: "52.00"}
              - buy: {id: ST2, by: ALGO, qty: 30, stop: "50.30", price: "50.50"}
              - buy: {id: LIFT, by: FUND, qty: 10, price: "52.00"}
              - expect: {orders: {ST2: {triggered: true, status: NEW}}}
              - amend: {id: ST2, by: ALGO, qty: 20, stop: "50.30", as: ST2b}
              - amend: {id: ST2b, by: ALGO, qty: 10, stop: "50.40", as: ST2c}
              - expect:
                  orders: {ST2b: {qty: 20}}
                  events: [{type: CancelRejected, clOrdId: ST2c, code: INVALID_STOP_PRICE}]
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures().toString());
        // explain: no crash for a stop market order after an auction, and no auction lines while it waits.
        String stop = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "STOP1")));
        assertFalse(stop.contains("auction"), stop);
        assertTrue(stop.contains("waiting off the book"), stop);
        String limit = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "SL2")));
        assertFalse(limit.contains("auction"), limit);
        assertTrue(limit.contains("stop 41.00, while waiting off the book"), limit);
    }

    @Test
    void tradeBustEdgeCases() {
        String yaml = """
            venue: {start: "09:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            participants:
              - {id: SELLER, positionCheck: true, positions: {XYZ: 100}}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - buy: {id: B, by: MM, qty: 100, price: "50.00"}
              - sell: {id: S, by: SELLER, qty: 100, price: "50.00"}
              - at: "09:30:00"
              - expect: {auction: {auction: OPENING, price: "50.00", volume: 100}, positions: {SELLER: {}}}
              # An auction trade can be busted; the auction price stays the open price.
              - bust: 1
              - expect:
                  stats: {XYZ: {open: "50.00", volume: 0, trades: 0}}
                  orders: {B: {status: FILLED, cum: 0, busted: 100}, S: {status: FILLED, cum: 0, busted: 100}}
                  positions: {SELLER: {XYZ: 100}}
              # The seller's position is back, so position checks allow selling it again.
              - sell: {id: S2, by: SELLER, qty: 100, price: "51.00"}
              - expect: {orders: {S2: NEW}}
              # A stop triggered by a busted trade stays triggered.
              - buy: {id: STOP, by: ALGO, qty: 10, stop: "51.00", price: "52.00"}
              - buy: {id: LIFT, by: FUND, qty: 10, price: "51.00"}
              - bust: 2
              - expect:
                  orders: {STOP: {triggered: true, status: FILLED, cum: 10}}
                  stats: {XYZ: {volume: 10, high: "51.00", low: "51.00", last: "51.00"}}
              # Busts are allowed after the close.
              - at: "16:05:00"
              - bust: {trade: 3}
              - expect:
                  events: [{type: TradeBusted, trade: 3}]
                  stats: {XYZ: {volume: 0, trades: 0, vwap: null}}
                  positions: {ALGO: {}, SELLER: {XYZ: 100}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        assertNull(result.venue().stats("XYZ").high(), "no trades left, so no high");
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "B")));
        assertTrue(explained.contains("busted by the venue (trade 1)"), explained);
        assertTrue(explained.contains("busted 100"), explained);

        String base = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              - sell: {id: S, by: MM, qty: 10, price: "50.00"}
              - buy: {id: B, by: FUND, qty: 10, price: "50.00"}
            """;
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(base + "  - bust: 7\n", null)).error().contains("Unknown trade 7"));
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(base + "  - bust: 1\n  - bust: 1\n", null)).error()
            .contains("already busted"));
        for (String bad : List.of("bust: 0", "bust: \"1\"", "bust: 1.5", "bust: {trade: 1, by: MM}", "bust: {}")) {
            ScenarioException e = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(base + "  - " + bad + "\n", null));
            assertTrue(e.getMessage().contains("step 3.bust"), bad + ": " + e.getMessage());
        }
    }

    @Test
    void anImmediateOrCancelOrderWithAMinimumQuantityTradesOnlyIfThatMuchIsThere() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, lot: 10}]
            steps:
              - sell: {id: S1, by: MM, qty: 30, price: "50.00"}
              - sell: {id: S2, by: MM, qty: 20, price: "50.10"}
              - buy: {id: TOO_MUCH, by: FUND, qty: 100, price: "50.10", tif: IOC, minQty: 60}
              - expect:
                  orders: {TOO_MUCH: {status: CANCELLED, cum: 0, minQty: 60}, S1: NEW, S2: NEW}
                  events: [{type: OrderCancelled, reason: MIN_QTY_UNFILLED}]
              # Only up to the limit counts: 30 at 50.00 is not enough for 40.
              - buy: {id: LIMITED, by: FUND, qty: 100, price: "50.00", tif: IOC, minQty: 40}
              - expect: {orders: {LIMITED: {status: CANCELLED, cum: 0}}}
              - buy: {id: ENOUGH, by: FUND, qty: 100, price: "50.10", tif: IOC, minQty: 40}
              - expect:
                  orders: {ENOUGH: {status: CANCELLED, cum: 50}, S1: FILLED, S2: FILLED}
                  events: [{type: OrderCancelled, reason: IOC_REMAINDER}]
              # Fill-or-kill with MinQty equal to its quantity is accepted (it means the same).
              - buy: {id: FOK, by: FUND, qty: 10, price: "50.10", tif: FOK, minQty: 10}
              - expect: {orders: {FOK: {status: CANCELLED, cum: 0}}, events: [{type: OrderCancelled, reason: FOK_UNFILLED}]}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "TOO_MUCH")));
        assertTrue(explained.contains("could not fill its minimum quantity"), explained);
        Scenario original = ScenarioParser.parse(yaml, null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("minQty: 60"), written);

        String base = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, lot: 10}]
            steps:
            """;
        for (String[] bad : new String[][] {
            {"buy: {id: B, by: F, qty: 100, price: \"50.00\", minQty: 50}", "Only immediate-or-cancel orders take a minimum quantity"},
            {"buy: {id: B, by: F, qty: 100, price: \"50.00\", tif: FOK, minQty: 50}", "Only immediate-or-cancel"},
            {"buy: {id: B, by: F, qty: 100, price: \"50.00\", tif: IOC, minQty: 110}", "must not exceed the order quantity"},
            {"buy: {id: B, by: F, qty: 100, price: \"50.00\", tif: IOC, minQty: 15}", "multiple of the lot size 10"}}) {
            ScenarioRunner.Result rejected = ScenarioRunner.run(ScenarioParser.parse(base + "  - " + bad[0]
                + "\n  - expect: {events: [{type: OrderRejected, code: INVALID_MIN_QTY}]}\n", null));
            assertTrue(rejected.passed(), bad[0] + ": " + rejected.failures() + " " + rejected.error());
            String text = rejected.venue().events().stream().filter(e -> e instanceof Event.OrderRejected)
                .map(e -> ((Event.OrderRejected) e).text()).findFirst().orElse("");
            assertTrue(text.contains(bad[1]), bad[0] + ": " + text);
        }
    }

    @Test
    void aMidpointPegTradesHiddenAtTheMidpointAndFollowsIt() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              # No quotes, no midpoint: it waits off the book; an IOC one has nothing to trade at.
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - buy: {id: IOC, by: FUND, qty: 10, type: MIDPOINT_PEG, tif: IOC}
              - expect:
                  orders: {PEG: {status: NEW}}
                  events: [{type: OrderCancelled, id: IOC, reason: NO_MIDPOINT}]
              - sell: {id: ASK, by: MM, qty: 100, price: "50.10"}
              - buy: {id: BID, by: MM, qty: 100, price: "50.00"}
              - expect:
                  orders: {PEG: {price: "50.05"}}
                  events: [{type: OrderRepriced, id: PEG, price: "50.05"}]
                  book: {bids: [["50.00", 100]], asks: [["50.10", 100]]}
              # Two pegs meet at the midpoint.
              - sell: {id: DARK, by: OTHER, qty: 4, type: MIDPOINT_PEG}
              - expect: {trades: [{price: "50.05", qty: 4}], orders: {DARK: FILLED, PEG: {cum: 4}}}
              # The bid moves up: the midpoint is between ticks, and the peg follows it.
              - buy: {id: BID2, by: MM, qty: 10, price: "50.01"}
              - expect: {orders: {PEG: {price: "50.055"}}, book: {bids: [["50.01", 10], ["50.00", 100]]}}
              # An incoming sell meets the hidden peg first: it bids more than the displayed bid.
              - sell: {id: HIT, by: SELLER, qty: 10}
              - expect: {trades: [{price: "50.055", qty: 6}, {price: "50.01", qty: 4}], orders: {PEG: FILLED}}
              # With a limit below the midpoint it rests at its limit.
              - buy: {id: LIM, by: FUND, qty: 10, type: MIDPOINT_PEG, price: "49.90"}
              - expect: {orders: {LIM: {price: "49.90", pegLimit: "49.90"}}}
              # Amending the limit to above the midpoint pegs it at the midpoint again, behind other orders.
              - amend: {id: LIM, by: FUND, as: LIM2, price: "50.50"}
              - expect: {orders: {LIM2: {price: "50.055", pegLimit: "50.50"}}}
              # A post-only order that would meet it is refused without showing its price.
              - sell: {id: PO, by: MM, qty: 10, price: "50.02", postOnly: true}
              - expect: {events: [{type: OrderRejected, code: WOULD_TAKE_LIQUIDITY}]}
              # The offer goes away: no midpoint, so the peg leaves the book until there is one.
              - cancel: {id: ASK, by: MM}
              - expect: {events: [{type: OrderRepriced, id: LIM2}]}
              - sell: {id: ASK2, by: MM, qty: 100, price: "50.03"}
              - expect: {orders: {LIM2: {price: "50.02"}}}
              # A halt ends continuous trading: pegs are cancelled, and none are accepted until it resumes.
              - halt: XYZ
              - expect: {events: [{type: OrderCancelled, id: LIM2, reason: PEG_OUTSIDE_CONTINUOUS}]}
              - buy: {id: HALTED, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - expect: {events: [{type: OrderRejected, code: TIF_NOT_ALLOWED_IN_PHASE}]}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        String text = result.venue().events().stream().filter(e -> e instanceof Event.OrderRejected)
            .map(e -> ((Event.OrderRejected) e).text()).filter(t -> t.startsWith("Post-only")).findFirst().orElse("");
        assertTrue(text.endsWith("would trade against hidden liquidity"), text);
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "PEG")));
        assertTrue(explained.contains("midpoint peg (not displayed)"), explained);
        assertTrue(explained.contains("re-pegged 50.05 → 50.055"), explained);
        Scenario original = ScenarioParser.parse(yaml, null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("type: \"MIDPOINT_PEG\""), written);
        ScenarioRunner.Result rerun = ScenarioRunner.run(ScenarioParser.parse(written, null));
        assertTrue(rerun.passed(), "the written scenario runs the same: " + rerun.failures() + " " + rerun.error() + "\n" + written);

        String base = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
            """;
        for (String[] bad : new String[][] {
            {"buy: {id: B, by: F, qty: 10, type: MIDPOINT_PEG, tif: GTC}", "INVALID_TIME_IN_FORCE"},
            {"buy: {id: B, by: F, qty: 10, type: MIDPOINT_PEG, display: 5}", "INVALID_DISPLAY_QTY"},
            {"buy: {id: B, by: F, qty: 10, type: MIDPOINT_PEG, postOnly: true}", "INVALID_POST_ONLY"},
            {"buy: {id: B, by: F, qty: 10, type: MIDPOINT_PEG, price: \"50.001\"}", "INVALID_TICK"}}) {
            ScenarioRunner.Result rejected = ScenarioRunner.run(ScenarioParser.parse(base + "  - " + bad[0]
                + "\n  - expect: {events: [{type: OrderRejected, code: " + bad[1] + "}]}\n", null));
            assertTrue(rejected.passed(), bad[0] + ": " + rejected.failures() + " " + rejected.error());
        }
    }

    @Test
    void midpointPegCasesFromTheReview() {
        String head = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, reference: "100.00"}]
            steps:
            """;
        // Pegs that cross when the midpoint moves meet at the new midpoint, whichever came first.
        for (String[] order : new String[][] {{"A", "B"}, {"B", "A"}}) {
            String a = "  - buy: {id: A, by: FUND, qty: 10, type: MIDPOINT_PEG}\n";
            String b = "  - sell: {id: B, by: OTHER, qty: 10, type: MIDPOINT_PEG, price: \"100.07\"}\n";
            String yaml = head + """
                  - buy: {id: BID, by: MM, qty: 100, price: "100.00"}
                  - sell: {id: ASK, by: MM, qty: 100, price: "100.10"}
                  - sell: {id: ASK2, by: MM, qty: 100, price: "100.20"}
                """ + (order[0].equals("A") ? a + b : b + a) + """
                  - cancel: {id: ASK, by: MM}
                  - expect: {trades: [{price: "100.10", qty: 10}]}
                """;
            ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
            assertTrue(result.passed(), order[0] + " first: " + result.failures() + " " + result.error());
        }
        // A peg trade that starts the price test starts it in the same update: the next short sale is re-priced.
        ScenarioRunner.Result trigger = ScenarioRunner.run(ScenarioParser.parse(head + """
              - buy: {id: BID, by: MM, qty: 100, price: "80.00"}
              - buy: {id: A, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - sell: {id: B, by: OTHER, qty: 10, type: MIDPOINT_PEG}
              - sell: {id: ASK, by: MM, qty: 100, price: "100.00"}
              - expect: {trades: [{price: "90.00", qty: 10}], events: [{type: ShortSaleRestricted, price: "90.00"}]}
              - sell: {id: S, by: SHORTY, qty: 10, price: "80.00", short: true}
              - expect: {noTrades: true, orders: {S: {price: "80.01"}}}
            """, null));
        assertTrue(trigger.passed(), trigger.failures() + " " + trigger.error());
        // However wide the spread, a short sale re-priced above the displayed bid meets a buy peg
        // above it, at the peg's price: above the best bid, so allowed.
        ScenarioRunner.Result wide = ScenarioRunner.run(ScenarioParser.parse(head + """
              - restrictShortSales: XYZ
              - buy: {id: BID, by: MM, qty: 100, price: "1.00"}
              - sell: {id: ASK, by: MM, qty: 100, price: "2000.00"}
              - buy: {id: A, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - sell: {id: S, by: SHORTY, qty: 10, price: "1.00", short: true}
              - expect: {trades: [{price: "1000.50", qty: 10}], orders: {S: FILLED, A: FILLED}}
            """, null));
        assertTrue(wide.passed(), wide.failures() + " " + wide.error());
        // Displayed orders come before hidden pegs at the same price, whatever their time.
        ScenarioRunner.Result display = ScenarioRunner.run(ScenarioParser.parse(head + """
              - sell: {id: ASK, by: MM, qty: 100, price: "100.10"}
              - buy: {id: BID, by: MM, qty: 100, price: "99.90"}
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG, price: "100.00"}
              - buy: {id: LIT, by: MM, qty: 10, price: "100.00"}
              - expect: {orders: {LIT: {ahead: 0}}}
              - sell: {id: HIT, by: SELLER, qty: 10, price: "100.00"}
              - expect: {orders: {LIT: FILLED, PEG: {cum: 0}}}
            """, null));
        assertTrue(display.passed(), display.failures() + " " + display.error());
        assertTrue(EventText.describe(display.venue().events().stream()
            .filter(e -> e instanceof Event.OrderAccepted accepted && accepted.clOrdId().equals("PEG")).findFirst().orElseThrow())
            .contains("@ MID limit 100.00"));
    }

    @Test
    void underTheShortSalePriceTestShortSalesStayAboveHiddenPegBids() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              - buy: {id: BID, by: MM, qty: 100, price: "50.00"}
              - sell: {id: ASK, by: MM, qty: 100, price: "50.10"}
              - buy: {id: BPEG, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - sell: {id: SPEG, by: FUND, qty: 10, type: MIDPOINT_PEG, price: "50.09", short: true}
              - sell: {id: XPEG, by: FUND, qty: 10, type: MIDPOINT_PEG, price: "50.09", short: exempt}
              - restrictShortSales: XYZ
              - expect:
                  events: [{type: OrderCancelled, id: SPEG, reason: SHORT_SALE_PRICE_TEST}]
                  orders: {XPEG: NEW, BPEG: {price: "50.05"}}
              - sell: {id: NEWPEG, by: FUND, qty: 10, type: MIDPOINT_PEG, short: true}
              - expect: {events: [{type: OrderRejected, code: SHORT_SALE_PRICE_TEST}]}
              # A short sale is re-priced one tick above the best displayed bid, not above the hidden
              # peg: it trades with the peg at the midpoint, above the best bid.
              - sell: {id: SS, by: SHORTER, qty: 10, price: "50.00", short: true}
              - expect:
                  trades: [{price: "50.05", qty: 10}]
                  orders: {SS: FILLED, BPEG: FILLED}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    private static void passes(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void limitUpLimitDownBandsMoveWithTheFiveMinuteMean() {
        String head = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
            """;
        // A move of 1% or more takes effect once the bands are 30 seconds old. Orders resting at the
        // band follow it to their own limit, and trade with what they reach; a post-only one does not
        // move to a price where it would trade.
        passes(head + """
              - buy: {id: H, by: FUND, qty: 1000, price: "53.00", hidden: true}
              - buy: {id: PO, by: FUND, qty: 100, price: "55.00", hidden: true, postOnly: true}
              - expect: {orders: {H: {price: "52.50"}, PO: {price: "52.50"}}, noTrades: true}
              - sell: {id: S1, by: MM, qty: 100, price: "52.50"}
              - expect: {trades: [{price: "52.50", qty: 100, buyer: FUND}]}
              - sell: {id: S2, by: MM, qty: 100, price: "54.00"}
              - {at: "10:00:29", buy: {id: LATE, by: FUND2, qty: 10, price: "60.00", hidden: true}}
              - expect: {orders: {LATE: {price: "52.50"}}, noTrades: true}
              - at: "10:00:30"
              - expect:
                  events: [{type: PriceBand, time: "10:00:30", reference: "52.50", lower: "49.88", upper: "55.13"}]
                  trades: [{price: "54.00", qty: 10, buyer: FUND2}]
                  orders: {H: {price: "53.00"}, PO: {price: "52.50"}, LATE: FILLED}
            """);
        // The mean is of the trades of the last five minutes: one leaving it can move the reference.
        passes(head + """
              - buy: {id: B1, by: A, qty: 100, price: "50.60"}
              - sell: {id: S1, by: B, qty: 100, price: "50.60"}
              - at: "10:00:30"
              - expect: {events: [{type: PriceBand, reference: "50.60", lower: "48.07", upper: "53.13"}]}
              - {at: "10:04:00", buy: {id: B2, by: A, qty: 100, price: "49.80"}}
              - sell: {id: S2, by: B, qty: 100, price: "49.80"}
              - at: "10:04:59"
              - expect: {trades: [{price: "49.80"}], orders: {S2: FILLED}}
              - at: "10:05:00"
              - expect: {events: [{type: PriceBand, time: "10:05:00", reference: "49.80", lower: "47.31", upper: "52.29"}]}
            """);
    }

    @Test
    void limitUpLimitDownBandWidthsAndDoubling() {
        // Tier 1 above $3: 5%; Tier 2: 10%; $0.75 to $3: 20%; below $0.75: the lesser of $0.15 and 75%.
        // In the last 25 minutes Tier 1, and Tier 2 at $3 or less, double.
        passes("""
            venue: {start: "15:34:00"}
            instruments:
              - {symbol: T1, tick: "0.01", reference: "50.00", luld: 1}
              - {symbol: T2, tick: "0.01", reference: "50.00", luld: 2}
              - {symbol: LOW, tick: "0.01", reference: "2.00", luld: 2}
              - {symbol: SUB, tick: "0.0001", reference: "0.5000", luld: 2}
            steps:
              - expect:
                  events:
                    - {type: PriceBand, symbol: T1, lower: "47.50", upper: "52.50"}
                    - {type: PriceBand, symbol: T2, lower: "45.00", upper: "55.00"}
                    - {type: PriceBand, symbol: LOW, lower: "1.60", upper: "2.40"}
                    - {type: PriceBand, symbol: SUB, lower: "0.3500", upper: "0.6500"}
              - at: "15:35:00"
              - expect:
                  events:
                    - {type: PriceBand, symbol: T1, time: "15:35:00", lower: "45.00", upper: "55.00"}
                    - {type: PriceBand, symbol: LOW, lower: "1.20", upper: "2.80"}
                    - {type: PriceBand, symbol: SUB, lower: "0.2000", upper: "0.8000"}
              - buy: {id: X2, by: A, symbol: T2, qty: 1, price: "56.00"}
              - expect: {orders: {X2: {price: "55.00"}}}
            """);
    }

    @Test
    void limitUpLimitDownStopsImmediateOrdersAndClampsPegsAndAmends() {
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - sell: {id: A1, by: MM, qty: 100, price: "52.00"}
              - sell: {id: A2, by: MM, qty: 100, price: "53.00"}
              - buy: {id: IOC, by: FUND, qty: 150, price: "54.00", tif: IOC}
              - expect:
                  trades: [{price: "52.00", qty: 100}]
                  events: [{type: OrderCancelled, id: IOC, reason: PRICE_BAND, cancelledQty: 50}]
              - buy: {id: FOK, by: FUND, qty: 50, price: "54.00", tif: FOK}
              - buy: {id: FOK2, by: FUND, qty: 50, price: "52.00", tif: FOK}
              - expect:
                  noTrades: true
                  events:
                    - {type: OrderCancelled, id: FOK, reason: PRICE_BAND}
                    - {type: OrderCancelled, id: FOK2, reason: FOK_UNFILLED}
              # The midpoint of 52.40 and 53.00 is above the upper band: a buy peg waits at the band.
              - buy: {id: BID, by: MM, qty: 100, price: "52.40"}
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - expect: {orders: {PEG: {price: "52.50"}}, noTrades: true}
              # An amend through the band rests at it, as a new order would.
              - amend: {id: BID, by: MM, price: "60.00"}
              - expect:
                  orders: {BID: {price: "52.50"}}
                  events: [{type: LimitStateChanged, state: LIMIT_UP, band: "52.50", pauseAt: "10:00:15"}]
            """);
    }

    @Test
    void limitUpLimitDownEndsWithContinuousTradingAndStartsAgainFromTheClose() {
        passes("""
            venue: {start: "15:59:50"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - buy: {id: B, by: FUND, qty: 100, price: "60.00"}
              - expect:
                  events:
                    - {type: OrderRepriced, id: B, price: "55.00", limit: "60.00"}
                    - {type: LimitStateChanged, state: LIMIT_UP, band: "55.00", pauseAt: "16:00:05"}
              - at: "16:00:00"
              - expect:
                  phase: CLOSING_CALL
                  events:
                    - {type: LimitStateChanged, state: NORMAL}
                    - {type: OrderRepriced, id: B, oldPrice: "55.00", price: "60.00"}
              - sell: {id: S, by: MM, qty: 100, price: "58.00"}
              - nextDay: true
              - expect:
                  positions: {FUND: {XYZ: 100}}
                  events: [{type: PriceBand, reference: "58.00", lower: "52.20", upper: "63.80"}]
            """);
        // A pause declared in the last 10 minutes is not reopened: the closing call takes over.
        passes("""
            venue: {start: "15:50:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - sell: {id: S, by: MM, qty: 100, price: "40.00"}
              - at: "15:50:15"
              - expect:
                  phase: VOLATILITY_INTERRUPTION
                  events: [{type: VolatilityInterruption, range: LULD, price: "45.00", endsAt: "16:00:00"}]
              - at: "16:00:00"
              - expect: {phase: CLOSING_CALL}
            """);
        // The opening print is the first reference and counts in the five-minute mean: with it, a
        // trade at 51.20 does not move the mean 1% (50.90), so the bands stay around 50.60.
        passes("""
            venue: {start: "09:00:00", open: "09:30:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - buy: {id: B, by: A, qty: 100, price: "50.60"}
              - sell: {id: S, by: B, qty: 100, price: "50.60"}
              - at: "09:30:00"
              - expect: {events: [{type: PriceBand, reference: "50.60", lower: "48.07", upper: "53.13"}]}
              - {at: "09:31:00", buy: {id: B2, by: A, qty: 100, price: "51.20"}}
              - sell: {id: S2, by: B, qty: 100, price: "51.20"}
              - buy: {id: B3, by: A, qty: 100, price: "53.50"}
              - expect: {trades: [{price: "51.20"}], orders: {B3: {price: "53.13"}}}
            """);
    }

    @Test
    void limitUpLimitDownCasesFromTheReview() {
        // A short sale held at the band (no bid, so no price test floor) follows the band as a long sale does.
        passes("""
            venue: {start: "15:30:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - restrictShortSales: XYZ
              - sell: {id: SS, by: A, qty: 100, price: "40.00", short: true, hidden: true}
              - sell: {id: LS, by: B, qty: 100, price: "40.00", hidden: true}
              - expect: {orders: {SS: {price: "47.50"}, LS: {price: "47.50"}}}
              - at: "15:36:00"
              - expect:
                  events: [{type: PriceBand, lower: "45.00", upper: "55.00"}]
                  orders: {SS: {price: "45.00"}, LS: {price: "45.00"}}
            """);
        // Held by the price test, a short sale still stays where it is when the bid goes away.
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - restrictShortSales: XYZ
              - buy: {id: BID, by: MM, qty: 100, price: "49.00"}
              - sell: {id: SS, by: A, qty: 100, price: "48.00", short: true}
              - expect: {orders: {SS: {price: "49.01"}}}
              - cancel: {id: BID, by: MM}
              - expect: {orders: {SS: {price: "49.01"}}}
            """);
        // A pause whose reopening would come after 15:50 does not reopen: it runs into the closing call.
        passes("""
            venue: {start: "15:46:45"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - sell: {id: S1, by: MM, qty: 100, price: "40.00"}
              - at: "15:47:00"
              - expect: {events: [{type: VolatilityInterruption, range: LULD, endsAt: "16:00:00"}]}
              - buy: {id: B1, by: X, qty: 100, price: "46.00"}
              - at: "15:53:00"
              - expect: {phase: VOLATILITY_INTERRUPTION, noTrades: true}
              - at: "16:00:00"
              - expect: {phase: CLOSING_CALL}
            """);
        // explain says why a long sale was re-priced: the band, not the short sale price test.
        ScenarioRunner.Result luld = ScenarioRunner.run(ScenarioParser.parse(Path.of("examples/luld.yaml")));
        String dump = String.join("\n", Explainer.explain(luld.venue(), Expectations.findOrder(luld.venue(), "DUMP2")));
        assertTrue(dump.contains("priced through the Limit Up-Limit Down lower band"), dump);
        assertFalse(dump.contains("under the short sale price test"), dump);
    }

    @Test
    void hiddenOrderCasesFromTheReview() {
        String head = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: DESK1, stpGroup: FIRM}, {id: DESK2, stpGroup: FIRM}]
            steps:
            """;
        // The price test's floor is the displayed bid: a short sale's price does not show a hidden
        // bid, and it may trade with one above the best bid, new or re-priced down to it.
        ScenarioRunner.Result floor = ScenarioRunner.run(ScenarioParser.parse(head + """
              - restrictShortSales: XYZ
              - buy: {id: BID, by: MM, qty: 100, price: "50.00"}
              - sell: {id: ASK, by: MM, qty: 100, price: "50.10"}
              - buy: {id: DARK, by: FUND, qty: 100, price: "50.05", hidden: true}
              - sell: {id: SH, by: HEDGE, qty: 10, price: "50.06", short: true}
              - sell: {id: SH2, by: HEDGE, qty: 10, price: "49.00", short: true}
              - expect:
                  trades: [{price: "50.05", qty: 10, buyer: FUND}]
                  orders: {SH: NEW, SH2: FILLED}
              - sell: {id: SI, by: HEDGE, qty: 10, price: "50.05", tif: IOC, short: true}
              - expect: {trades: [{price: "50.05", qty: 10}], orders: {SI: FILLED}}
              - cancel: {id: DARK, by: FUND}
              - sell: {id: SH3, by: HEDGE, qty: 10, price: "49.00", short: true}
              - expect:
                  noTrades: true
                  orders: {SH3: {price: "50.01"}}
                  book: {XYZ: {bids: [["50.00", 100]], asks: [["50.01", 10], ["50.06", 10], ["50.10", 100]]}}
            """, null));
        assertTrue(floor.passed(), floor.failures() + " " + floor.error());
        // The bid falls: a re-priced short sale follows it down and trades with a hidden bid on the way.
        ScenarioRunner.Result follow = ScenarioRunner.run(ScenarioParser.parse(head + """
              - restrictShortSales: XYZ
              - buy: {id: BID, by: MM, qty: 100, price: "50.00"}
              - buy: {id: BID2, by: MM, qty: 100, price: "50.05"}
              - sell: {id: ASK, by: MM, qty: 100, price: "50.10"}
              - sell: {id: SH, by: HEDGE, qty: 10, price: "49.00", short: true}
              - buy: {id: DARK, by: FUND, qty: 10, price: "50.03", hidden: true}
              - expect: {noTrades: true, orders: {SH: {price: "50.06"}}}
              - cancel: {id: BID2, by: MM}
              - expect:
                  events: [{type: OrderRepriced, id: SH, oldPrice: "50.06", price: "50.01"}]
                  trades: [{price: "50.03", qty: 10, buyer: FUND, seller: HEDGE}]
                  orders: {SH: FILLED, DARK: FILLED}
            """, null));
        assertTrue(follow.passed(), follow.failures() + " " + follow.error());
        // A short sale moved down meets pegs only after they follow the new quotes: none at an old midpoint.
        ScenarioRunner.Result stale = ScenarioRunner.run(ScenarioParser.parse(head + """
              - restrictShortSales: XYZ
              - buy: {id: B2, by: MM, qty: 100, price: "49.90"}
              - buy: {id: B1, by: MM, qty: 100, price: "50.04"}
              - sell: {id: S, by: HEDGE, qty: 10, price: "49.95", short: true}
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG}
              - expect: {orders: {S: {price: "50.05"}, PEG: {price: "50.045"}}}
              - cancel: {id: B1, by: MM}
              - expect: {noTrades: true, orders: {S: {price: "49.95"}, PEG: {price: "49.925"}}}
            """, null));
        assertTrue(stale.passed(), stale.failures() + " " + stale.error());
        // An iceberg short sale that trades when moved rests with a fresh peak.
        ScenarioRunner.Result iceberg = ScenarioRunner.run(ScenarioParser.parse(head + """
              - restrictShortSales: XYZ
              - buy: {id: B2, by: MM, qty: 100, price: "49.90"}
              - buy: {id: B1, by: MM, qty: 100, price: "50.04"}
              - sell: {id: S, by: HEDGE, qty: 1000, display: 100, price: "49.95", short: true}
              - buy: {id: H, by: FUND, qty: 150, price: "50.00", hidden: true}
              - cancel: {id: B1, by: MM}
              - expect:
                  trades: [{price: "50.00", qty: 150}]
                  book: {XYZ: {asks: [["49.95", 100]]}}
            """, null));
        assertTrue(iceberg.passed(), iceberg.failures() + " " + iceberg.error());
        // Fill-or-kill counts an iceberg's reserve before hidden orders at its price: they come after it.
        ScenarioRunner.Result fok = ScenarioRunner.run(ScenarioParser.parse(head + """
              - sell: {id: ICE, by: MM, qty: 100, price: "50.00", display: 10}
              - sell: {id: H, by: FUND, qty: 50, price: "50.00", hidden: true}
              - sell: {id: OWN, by: DESK1, qty: 10, price: "50.00", hidden: true}
              - buy: {id: FOK, by: DESK2, qty: 150, price: "50.00", tif: FOK, stp: CANCEL_TAKER}
              - expect: {orders: {FOK: FILLED, ICE: FILLED, H: FILLED, OWN: NEW}}
              - buy: {id: PEG, by: FUND, qty: 10, type: MIDPOINT_PEG, hidden: true}
              - expect: {orders: {PEG: {status: NEW, hidden: false}}}
            """, null));
        assertTrue(fok.passed(), fok.failures() + " " + fok.error());
    }

    @Test
    void aPostOnlyOrderOnlyRestsAndLeavesTheBookWhenACallPhaseStarts() {
        String yaml = """
            venue: {start: "09:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              # Not in the opening call: whatever trades in an auction is not passive.
              - buy: {id: EARLY, by: FUND, qty: 10, price: "49.00", postOnly: true}
              - expect: {events: [{type: OrderRejected, code: TIF_NOT_ALLOWED_IN_PHASE}]}
              - sell: {id: ASK, by: MM, qty: 50, price: "50.00", tif: GTC}
              - at: "09:30:00"
              - buy: {id: CROSS, by: FUND, qty: 10, price: "50.00", postOnly: true}
              - expect: {events: [{type: OrderRejected, code: WOULD_TAKE_LIQUIDITY}], orders: {ASK: {cum: 0}}}
              - buy: {id: BID, by: FUND, qty: 10, price: "49.99", postOnly: true}
              - expect: {orders: {BID: {status: NEW, postOnly: true}, ASK: {postOnly: false}}}
              # Amended to a price that would trade: refused, and the order stays as it was.
              - amend: {id: BID, by: FUND, as: BID2, price: "50.00"}
              - expect:
                  events: [{type: CancelRejected, code: WOULD_TAKE_LIQUIDITY}]
                  orders: {BID: {status: NEW, price: "49.99"}}
              - amend: {id: BID, by: FUND, as: BID3, price: "49.98", qty: 20}
              - expect: {orders: {BID3: {status: NEW, price: "49.98", qty: 20}}}
              # It trades when someone else takes it.
              - sell: {id: HIT, by: MM, qty: 5, price: "49.98"}
              - expect: {orders: {BID3: {status: PARTIALLY_FILLED, cum: 5}, HIT: FILLED}}
              # A halt is a call phase: the rest of the post-only order is deleted, the GTC offer stays.
              - halt: XYZ
              - expect:
                  orders: {BID3: {status: CANCELLED, cum: 5}, ASK: NEW}
                  events: [{type: OrderCancelled, id: BID3, reason: POST_ONLY_CALL_PHASE}]
              - resume: XYZ
              - sell: {id: GTC_ASK, by: MM, qty: 10, price: "50.50", tif: GTC, postOnly: true}
              - sell: {id: DAY_ASK, by: MM, qty: 10, price: "50.60", postOnly: true}
              - at: "16:00:00"
              - expect: {orders: {GTC_ASK: CANCELLED, DAY_ASK: CANCELLED}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "BID3")));
        assertTrue(explained.contains("post-only orders leave the book"), explained);
        Scenario original = ScenarioParser.parse(yaml, null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("postOnly: true"), written);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(written, null)).passed(), "the written scenario runs the same");

        String base = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
            """;
        for (String[] bad : new String[][] {
            {"buy: {id: B, by: F, qty: 10, postOnly: true}", "Only limit orders"},
            {"buy: {id: B, by: F, qty: 10, price: \"50.00\", stop: \"50.00\", postOnly: true}", "Only limit orders"},
            {"buy: {id: B, by: F, qty: 10, price: \"50.00\", tif: IOC, postOnly: true}", "only be DAY, GTC or GTD"}}) {
            ScenarioRunner.Result rejected = ScenarioRunner.run(ScenarioParser.parse(base + "  - " + bad[0]
                + "\n  - expect: {events: [{type: OrderRejected, code: INVALID_POST_ONLY}]}\n", null));
            assertTrue(rejected.passed(), bad[0] + ": " + rejected.failures() + " " + rejected.error());
            String text = rejected.venue().events().stream().filter(e -> e instanceof Event.OrderRejected)
                .map(e -> ((Event.OrderRejected) e).text()).findFirst().orElse("");
            assertTrue(text.contains(bad[1]), bad[0] + ": " + text);
        }
        ScenarioException notABoolean = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
            base + "  - buy: {id: B, by: F, qty: 10, price: \"50.00\", postOnly: yes please}\n", null));
        assertTrue(notABoolean.getMessage().contains("postOnly"), notABoolean.getMessage());
    }

    @Test
    void aPostOnlyOrderIsDeletedWhenAVolatilityInterruptionOrTheClosingCallStarts() {
        String yaml = """
            venue: {start: "09:00:00"}
            instruments: [{symbol: XYZ, reference: "50.00", dynamicRangePercent: "1"}]
            steps:
              - at: "09:30:00"
              - buy: {id: P, by: FUND, qty: 10, price: "49.00", tif: GTC, postOnly: true}
              - sell: {id: S, by: MM, qty: 10, price: "49.50"}
              # 49.00 is 2% away from 50.00: the trade would leave the range and interrupts trading.
              - sell: {id: AGG, by: MM2, qty: 20, price: "49.00"}
              - expect:
                  phase: {XYZ: VOLATILITY_INTERRUPTION}
                  orders: {P: {status: CANCELLED, cum: 0}}
                  events: [{type: OrderCancelled, id: P, reason: POST_ONLY_CALL_PHASE}]
              - at: "10:30:00"
              - buy: {id: G, by: FUND, qty: 10, price: "48.00", tif: GTC, postOnly: true}
              - expect: {orders: {G: NEW}}
              # GTC, but every day ends with the closing call: it does not reach the next day.
              - nextDay: true
              - expect:
                  phase: {XYZ: OPENING_CALL}
                  orders: {G: CANCELLED}
                  events: [{type: OrderCancelled, id: G, reason: POST_ONLY_CALL_PHASE, time: "16:00:00"}]
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void theShortSalePriceTestKeepsShortSalesAboveTheBestBid() {
        String yaml = """
            venue: {start: "09:30:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            participants: [{id: HOLDER, positionCheck: true}]
            steps:
              # Under position checks a long sale needs the shares; a short sale does not.
              - sell: {id: LONG, by: HOLDER, qty: 10, price: "52.00"}
              - expect: {events: [{type: OrderRejected, code: INSUFFICIENT_POSITION}]}
              - sell: {id: SHORT, by: HOLDER, qty: 10, price: "52.00", short: true}
              - expect: {orders: {SHORT: {status: NEW, shortSale: SHORT}}}
              # A trade 10% below the previous close (the reference price on day 1) starts the test.
              - buy: {id: B1, by: MM, qty: 100, price: "45.00"}
              - sell: {id: S1, by: FUND, qty: 100, price: "45.00"}
              - expect: {events: [{type: ShortSaleRestricted, symbol: XYZ, price: "45.00", previousClose: "50.00", throughDay: 2}]}
              - buy: {id: B2, by: MM, qty: 100, price: "44.90"}
              # A short sale at or below the bid rests one tick above it instead of trading.
              - sell: {id: SS, by: FUND, qty: 50, price: "44.80", short: true}
              - expect:
                  events: [{type: OrderRepriced, id: SS, oldPrice: "44.80", price: "44.91", limit: "44.80"}]
                  orders: {SS: {status: NEW, price: "44.91", cum: 0}, B2: {cum: 0}}
              # Exempt and long sales trade as usual.
              - sell: {id: EXEMPT, by: FUND, qty: 10, price: "44.90", short: exempt}
              - sell: {id: PLAIN, by: FUND, qty: 10, price: "44.90"}
              - expect: {orders: {EXEMPT: FILLED, PLAIN: FILLED, B2: {cum: 20}}}
              # Market short sales are refused; an IOC short sale at the bid is cancelled, not re-priced.
              - sell: {id: MKT, by: FUND, qty: 10, short: true}
              - expect: {events: [{type: OrderRejected, code: SHORT_SALE_PRICE_TEST}]}
              - sell: {id: IOC, by: FUND, qty: 10, price: "44.90", tif: IOC, short: true}
              - expect: {orders: {IOC: {status: CANCELLED, cum: 0}}, events: [{type: OrderCancelled, reason: SHORT_SALE_PRICE_TEST}]}
              # When the bid falls, the short sale follows it down to its own limit.
              - cancel: {id: B2, by: MM}
              - buy: {id: B3, by: MM, qty: 100, price: "44.70"}
              - expect:
                  events: [{type: OrderRepriced, id: SS, price: "44.80"}]
                  orders: {SS: {price: "44.80"}}
              # An amend below the bid is accepted one tick above it.
              - amend: {id: SS, by: FUND, as: SS2, price: "44.60"}
              - expect: {orders: {SS2: {price: "44.71", status: NEW}}}
              - buy: {id: TAKE, by: MM2, qty: 50, price: "44.75"}
              - expect: {orders: {SS2: {status: FILLED, avgPx: "44.71"}, TAKE: FILLED}}
              # The test holds through the next trading day, then ends.
              - nextDay: true
              - sell: {id: MKT2, by: FUND, qty: 10, short: true}
              - expect: {events: [{type: OrderRejected, code: SHORT_SALE_PRICE_TEST}]}
              - nextDay: true
              - sell: {id: MKT3, by: FUND, qty: 10, short: true}
              - expect: {events: [{type: OrderAccepted, id: MKT3}]}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "SS2")));
        assertTrue(explained.contains("marked short") && explained.contains("one tick above"), explained);
        Scenario original = ScenarioParser.parse(yaml, null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("short: true") && written.contains("short: \"exempt\""), written);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(written, null)).passed(), "the written scenario runs the same");

        ScenarioException buyShort = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
            "instruments: [{symbol: XYZ}]\nsteps:\n  - sell: {id: S, by: F, qty: 1, price: \"1.00\", short: maybe}\n", null));
        assertTrue(buyShort.getMessage().contains("short"), buyShort.getMessage());
        ScenarioRunner.Result marked = ScenarioRunner.run(ScenarioParser.parse(
            "instruments: [{symbol: XYZ}]\nsteps:\n  - buy: {id: B, by: F, qty: 1, price: \"1.00\", short: true}\n"
                + "  - expect: {events: [{type: OrderRejected, code: INVALID_SIDE}]}\n", null));
        assertTrue(marked.passed(), marked.failures() + " " + marked.error());
    }

    @Test
    void anAuctionTradeThatStartsThePriceTestFinishesTheAuctionFirst() {
        String yaml = """
            venue: {start: "09:00:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - sell: {id: M1, by: MM, qty: 100}
              - sell: {id: MS, by: FUND, qty: 100, short: true}
              - buy: {id: B, by: BUYER, qty: 200, price: "45.00"}
              # The opening auction at 45.00 is 10% below the previous close: it completes, then the test starts.
              - at: "09:30:00"
              - expect:
                  orders: {M1: FILLED, MS: FILLED, B: FILLED}
                  events:
                    - {type: Trade, quantity: 100}
                    - {type: Trade, quantity: 100}
                    - {type: ShortSaleRestricted, price: "45.00"}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void shortSaleCasesFromTheReview() {
        String yaml = """
            venue: {start: "09:30:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              # A market-on-close short sale held off the book is cancelled when the test starts.
              - sell: {id: MOC, by: FUND, qty: 100, tif: MOC, short: true}
              - restrictShortSales: XYZ
              - expect: {orders: {MOC: CANCELLED}, events: [{type: OrderCancelled, id: MOC, reason: SHORT_SALE_PRICE_TEST}]}
              - buy: {id: B, by: MM, qty: 100, price: "49.00", tif: GTC}
              - sell: {id: SS, by: FUND, qty: 100, price: "48.00", tif: GTC, short: true}
              - expect: {orders: {SS: {price: "49.01"}}}
              # Restating the price the venue gave it keeps its own limit: it still follows the bid down.
              - amend: {id: SS, by: FUND, as: SS2, price: "49.01", qty: 90}
              - buy: {id: LOWER, by: MM, qty: 10, price: "48.50", tif: GTC}
              - cancel: {id: B, by: MM}
              - expect: {orders: {SS2: {price: "48.51", qty: 90}}}
              # A post-only amend is judged at the price asked for, as a new order is.
              - sell: {id: PO, by: FUND, qty: 10, price: "49.50", short: true, postOnly: true}
              - amend: {id: PO, by: FUND, as: PO2, price: "48.00"}
              - expect: {events: [{type: CancelRejected, code: WOULD_TAKE_LIQUIDITY}], orders: {PO: {price: "49.50"}}}
              - buy: {id: B2, by: MM, qty: 100, price: "48.50", tif: GTC}
              - expect: {orders: {SS2: {price: "48.51", cum: 0}}}
              # Day 3, starting in continuous trading: back at its own limit 48.00, it trades with the 48.50 bids.
              - nextDay: true
              - nextDay: true
              - expect:
                  orders: {SS2: {status: FILLED, cum: 90, avgPx: "48.5", price: "48.00"}, LOWER: FILLED, B2: {cum: 80}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void inACallPhaseShortSalesRestAboveTheLastContinuousBid() {
        String yaml = """
            venue: {start: "09:30:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - restrictShortSales: XYZ
              - expect: {events: [{type: ShortSaleRestricted, symbol: XYZ, price: none, throughDay: 2}]}
              - buy: {id: B, by: MM, qty: 100, price: "49.00"}
              - sell: {id: A, by: MM, qty: 100, price: "49.50"}
              - halt: XYZ
              # The bid when continuous trading stopped was 49.00: in the auction a short sale stays above it.
              - sell: {id: SS, by: FUND, qty: 100, price: "48.00", short: true}
              - expect: {orders: {SS: {price: "49.01"}}}
              - sell: {id: LONGSELL, by: MM, qty: 100, price: "48.50"}
              - buy: {id: BIG, by: FUND2, qty: 200, price: "49.00"}
              # The auction uncrosses at 49.00 or below, so the short sale (at its own 48.00 it would) does not trade.
              - resume: XYZ
              - expect: {orders: {SS: {status: NEW, cum: 0}, LONGSELL: FILLED}}
              # Back in continuous trading the floor is the live bid again: 49.00 (BIG's rest), so it stays at 49.01.
              - expect: {orders: {SS: {price: "49.01"}}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void anEarlyCloseDayRunsTheClosingCallAndAuctionEarlier() {
        String yaml = """
            venue: {start: "09:00:00", closingCall: "16:00:00", close: "16:05:00", date: "2027-12-23", earlyCloses: {"2027-12-24": "13:00"}}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - nextDay: true
              # Friday 24 December closes at 13:00: the closing call starts 5 minutes before.
              - buy: {id: D, by: FUND, qty: 10, price: "49.00"}
              - buy: {id: G, by: FUND, qty: 10, price: "48.00", tif: GTD, expireDay: 2}
              - at: "12:54:59"
              - expect: {phase: {XYZ: CONTINUOUS}}
              - at: "12:55:00"
              - expect: {phase: {XYZ: CLOSING_CALL}}
              - at: "13:00:00"
              - expect: {phase: {XYZ: CLOSED}, orders: {D: EXPIRED, G: EXPIRED}}
              # Monday 27 December has the usual hours again.
              - nextDay: true
              - at: "15:59:59"
              - expect: {day: 3, phase: {XYZ: CONTINUOUS}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        assertEquals(LocalTime.of(16, 5), result.venue().schedule().close());
        Scenario original = ScenarioParser.parse(yaml, null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("2027-12-24"), written);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(written, null)).passed(), written);

        String venue = "venue: {date: \"2027-12-23\", %s}\ninstruments: [{symbol: XYZ}]\nsteps: []\n";
        for (String[] bad : new String[][] {
            {"earlyCloses: {\"2027-12-25\": \"13:00\"}", "weekend day or holiday"},
            {"earlyCloses: {\"2027-12-24\": \"16:30\"}", "before the usual close"},
            {"earlyCloses: {\"2027-12-24\": \"09:32\"}", "after the open"},
            {"earlyCloses: {\"2027-12-24\": null}", "expected a closing time"},
            {"earlyCloses: [\"2027-12-24\"]", "expected dates with closing times"},
            {"earlyCloses: {\"24 Dec\": \"13:00\"}", "is not a date"},
            {"start: \"15:50:00\", earlyCloses: {\"2027-12-24\": \"13:00\"}", "must be after the start time"}}) {
            ScenarioException e = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(String.format(venue, bad[0]), null));
            assertTrue(e.getMessage().contains(bad[1]), bad[0] + ": " + e.getMessage());
        }
        ScenarioException noDate = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
            "venue: {earlyCloses: {\"2027-12-24\": \"13:00\"}}\ninstruments: [{symbol: XYZ}]\nsteps: []\n", null));
        assertTrue(noDate.getMessage().contains("needs venue.date"), noDate.getMessage());
    }

    @Test
    void aCorrectedTradeCountsAtItsNewPrice() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              - sell: {id: S1, by: MM, qty: 10, price: "50.00"}
              - sell: {id: S2, by: MM, qty: 10, price: "51.00"}
              - buy: {id: B, by: FUND, qty: 20, price: "51.00"}
              - expect: {orders: {B: {avgPrice: "50.5"}}, stats: {XYZ: {high: "51.00", low: "50.00", last: "51.00", vwap: "50.5"}}}
              - correct: {trade: 2, price: "52.00"}
              - expect:
                  events: [{type: TradeCorrected, trade: 2}]
                  orders: {B: {status: FILLED, cum: 20, avgPrice: "51", busted: 0}, S2: {status: FILLED, avgPrice: "52"}}
                  stats: {XYZ: {volume: 20, trades: 2, high: "52.00", low: "50.00", last: "52.00", vwap: "51"}}
                  positions: {FUND: {XYZ: 20}, MM: {XYZ: -20}}
              # Corrected twice, then busted at the corrected price.
              - correct: {trade: 2, price: "49.00"}
              - expect: {stats: {XYZ: {high: "50.00", low: "49.00", last: "49.00", vwap: "49.5"}}}
              - bust: 2
              - expect: {orders: {B: {cum: 10, avgPrice: "50"}}, stats: {XYZ: {volume: 10, vwap: "50", last: "50.00"}}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        String explained = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "B")));
        assertTrue(explained.contains("fill of 10 @ 51.00 corrected by the venue to 52.00 (trade 2): average price now 51"), explained);
        // The journal form replays to the same events.
        Scenario original = ScenarioParser.parse(yaml, null);
        Scenario replay = ScenarioParser.parse(ScenarioWriter.write(original.name(), null, original.config(), original.steps()), null);
        assertEquals(result.venue().events().size(), ScenarioRunner.run(replay).venue().events().size());

        String base = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              - sell: {id: S, by: MM, qty: 10, price: "50.00"}
              - buy: {id: B, by: FUND, qty: 10, price: "50.00"}
            """;
        for (String[] bad : new String[][] {
            {"correct: {trade: 7, price: \"50.10\"}", "Unknown trade 7"},
            {"correct: {trade: 1, price: \"50.005\"}", "multiple of the tick"},
            {"correct: {trade: 1, price: \"-1\"}", "must be positive"},
            {"correct: {trade: 1, price: \"50.00\"}", "already at 50.00"},
            {"bust: 1\n  - correct: {trade: 1, price: \"50.10\"}", "is busted"},
            {"nextDay: true\n  - correct: {trade: 1, price: \"50.10\"}", "earlier day"}}) {
            String error = ScenarioRunner.run(ScenarioParser.parse(base + "  - " + bad[0] + "\n", null)).error();
            assertTrue(error != null && error.contains(bad[1]), bad[0] + ": " + error);
        }
        for (String bad : List.of("correct: 1", "correct: {trade: 1}", "correct: {price: \"50\"}", "correct: {trade: 0, price: \"50\"}",
                "correct: {trade: 1, price: \"50\", by: MM}")) {
            ScenarioException e = assertThrows(ScenarioException.class, () -> ScenarioParser.parse(base + "  - " + bad + "\n", null));
            assertTrue(e.getMessage().contains("step 3.correct"), bad + ": " + e.getMessage());
        }
    }

    @Test
    void anAmendIntoBustedQuantityEndsTheOrderWithoutCallingItFilled() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ}]
            steps:
              - buy: {id: BID, by: MM, qty: 100, price: "50.00"}
              - buy: {id: OTHER, by: MM, qty: 10, price: "49.00"}
              - expect: {orders: {OTHER: {busted: 0}}}      # never busted: 0, not missing
              - sell: {id: HIT, by: FUND, qty: 30, price: "50.00"}
              - sell: {id: HIT2, by: FUND, qty: 10, price: "50.00"}
              - bust: 1
              # cum 10, busted 30: an amend to 20 leaves nothing to fill, but only 10 was filled.
              - amend: {id: BID, by: MM, qty: 20, as: BID2}
              - expect:
                  orders: {BID2: {status: CANCELLED, quantity: 20, cum: 10, leaves: 0, busted: 30}}
                  events: [{type: OrderReplaced, clOrdId: BID2, status: CANCELLED, leavesQty: 0}]
                  book: {bids: [["49.00", 10]]}
              # Down to the filled quantity, the matrix rule still applies: Filled.
              - buy: {id: B3, by: MM, qty: 50, price: "50.00"}
              - sell: {id: HIT3, by: FUND, qty: 20, price: "50.00"}
              - amend: {id: B3, by: MM, qty: 10, as: B3b}
              - expect: {orders: {B3b: {status: FILLED, quantity: 20, cum: 20}}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void severalTradingDays() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            participants:
              - {id: SLOW, maxMessagesPerSecond: 1}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            flows: [{symbol: XYZ, every: "60s", seed: 7}]
            steps:
              - at: "10:00:00"
              - sell: {id: A, by: ARB, qty: 10, price: "50.00", tif: GTC, display: 5}
              - buy: {id: Q0, by: SLOW, qty: 1, price: "40.00"}
              - buy: {id: B, by: FUND, qty: 10, price: "50.50", tif: ATC}
              - sell: {id: S, by: ARB, qty: 10, price: "49.00", tif: ATC}
              # nextDay during continuous trading runs the closing call and auction first.
              - nextDay: true
              - expect:
                  events:
                    - {type: AuctionCompleted, auction: CLOSING}
                    - {type: DayStarted, day: 2}
                  orders: {A: {status: NEW, display: 5}, B: FILLED}
              # The throttle window starts afresh: day 1's 10:00 is not within a second of day 2's 08:00.
              - {at: "08:00:00", buy: {id: Q1, by: SLOW, qty: 1, price: "40.00"}}
              - expect: {orders: {Q1: NEW}}
              # The flow quotes again on day 2.
              - at: "10:00:00"
              - expect: {day: 2, events: [{type: OrderAccepted, participant: FLOW-MM-XYZ}]}
              # A ClOrdID is unique within a day: B (filled on day 1) may be used again, A (still working) may not.
              - buy: {id: B, by: FUND, qty: 5, price: "40.00"}
              - sell: {id: A, by: ARB, qty: 5, price: "60.00"}
              - expect:
                  orders: {B: {status: NEW, qty: 5}, A: {status: NEW, qty: 10}}
                  rejects: [{clOrdId: A, code: DUPLICATE_CLORDID}]
              # Day 1's finished orders are still found while no order today has their id.
              - expect: {orders: {S: FILLED}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        assertEquals(2, result.venue().day());

        String base = """
            venue: {start: "09:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - at: "10:00:00"
              - sell: {id: S, by: MM, qty: 10, price: "50.00"}
              - buy: {id: B, by: FUND, qty: 10, price: "50.00"}
            """;
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(base + "  - nextDay: true\n  - bust: 1\n", null)).error()
            .contains("earlier day"));
        String ranged = base.replace("reference: \"50.00\"}", "reference: \"50.00\", dynamicRangePercent: 5, staticRangePercent: 5}");
        // A closing auction priced outside the static range is extended until resumed: the day cannot end.
        String stuck = ranged + """
              - buy: {id: B2, by: FUND, qty: 10, price: "60.00", tif: ATC}
              - sell: {id: S2, by: MM, qty: 10, price: "60.00", tif: ATC}
              - nextDay: true
            """;
        String error = ScenarioRunner.run(ScenarioParser.parse(stuck, null)).error();
        assertTrue(error != null && error.contains("has not closed"), error);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(stuck.replace("  - nextDay: true\n",
            "  - at: \"16:10:00\"\n  - resume: XYZ\n  - nextDay: true\n"), null)).passed());
        ScenarioException bad = assertThrows(ScenarioException.class,
            () -> ScenarioParser.parse(base + "  - nextDay: 2\n", null));
        assertTrue(bad.getMessage().contains("nextDay: true"), bad.getMessage());
    }

    @Test
    void nextDayWaitsForAClosingInterruptionThatEndsOnItsOwn() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments:
              - {symbol: XYZ, tick: "0.01", reference: "50.00", staticRangePercent: 5, interruption: 2m}
            steps:
              # The closing auction would trade at 54, outside the static range 47.50 to 52.50.
              - {at: "16:01:00", buy: {id: CB, by: MM, qty: 10, price: "54.00"}}
              - sell: {id: CS, by: ARB, qty: 10, price: "54.00"}
              - at: "16:05:30"
              - expect: {phase: VOLATILITY_INTERRUPTION}
              # A new sell brings the price back into the range before the interruption ends at 16:07.
              - sell: {id: CS2, by: ARB, qty: 20, price: "52.00"}
              - nextDay: true
              - expect:
                  events:
                    - {type: AuctionCompleted, auction: CLOSING, price: "52.00", time: "16:07:00"}
                    - {type: DayStarted, day: 2}
                  phase: OPENING_CALL
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
    }

    @Test
    void explanationsMarkTheDaysAndExpiryAtTheEndOfADay() throws IOException {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(Path.of("examples/multi-day.yaml")));
        List<String> gtc = Explainer.explain(result.venue(), result.venue().order("FUND", "GTC1"));
        assertEquals(List.of("  ──── day 1 ────", "  ──── day 2 ────"),
            gtc.stream().filter(line -> line.contains("────")).toList(), gtc.toString());
        assertTrue(gtc.indexOf("  ──── day 2 ────") > gtc.indexOf("  ──── day 1 ────") + 2, gtc.toString());
        List<String> gtd = Explainer.explain(result.venue(), result.venue().order("FUND", "GTD1"));
        assertTrue(gtd.stream().anyMatch(line -> line.endsWith("its expire time 20:00:00 was after the close,"
            + " so it expired when the day ended")), gtd.toString());
        // On a single day there are no markers.
        ScenarioRunner.Result oneDay = ScenarioRunner.run(ScenarioParser.parse(Path.of("examples/good-till-date.yaml")));
        for (OrderView order : oneDay.venue().orders()) {
            assertTrue(Explainer.explain(oneDay.venue(), order).stream().noneMatch(line -> line.contains("────")));
        }
    }

    @Test
    void aFlowIntervalPastMidnightNeverMovesTheClockBack() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            flows: [{symbol: XYZ, every: "20:00:00"}]
            steps:
              - at: "09:00:00"
              - nextDay: true
              - at: "23:00:00"
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        LocalTime last = LocalTime.MIN;
        for (Event event : result.venue().events()) {
            if (event instanceof Event.DayStarted) last = LocalTime.MIN;
            assertFalse(event.time().isBefore(last), "time went back: " + event);
            last = event.time();
        }
        ScenarioException tooLong = assertThrows(ScenarioException.class,
            () -> ScenarioParser.parse(yaml.replace("\"20:00:00\"", "1500m"), null));
        assertTrue(tooLong.getMessage().contains("less than a day"), tooLong.getMessage());
    }

    @Test
    void anExpiryBeforeTheNextDaysStartEndsTheOrderAtTheRoll() {
        for (String start : List.of("08:00:00", "10:00:00")) { // the second starts in continuous trading
            String yaml = """
                venue: {start: "%s", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
                instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
                steps:
                  - buy: {id: G, by: FUND, qty: 100, price: "49.50", tif: GTD, expire: "07:00:00", expireDay: 2}
                  - buy: {id: K, by: FUND, qty: 100, price: "49.40", tif: GTD, expire: "11:00:00", expireDay: 2}
                  - nextDay: true
                  - expect:
                      events:
                        - {type: OrderCancelled, clOrdId: G, reason: EXPIRED, time: "16:05:00"}
                        - {type: DayStarted, day: 2}
                      orders: {G: EXPIRED, K: NEW}
                  - sell: {id: S, by: ARB, qty: 100, price: "49.50"}
                  - at: "10:30:00"
                  - expect: {noTrades: true, day: 2.0}
                """.formatted(start);
            ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
            assertTrue(result.passed(), start + ": " + result.failures() + " " + result.error());
            List<String> why = Explainer.explain(result.venue(), result.venue().order("FUND", "G"));
            assertTrue(why.stream().anyMatch(line -> line.endsWith(
                "its expire time 07:00:00 on day 2 is not after that day's start, so it expired when day 1 ended")), why.toString());
            LocalTime last = LocalTime.MIN;
            for (Event event : result.venue().events()) {
                if (event instanceof Event.DayStarted) last = LocalTime.MIN;
                assertFalse(event.time().isBefore(last), "time went back: " + event);
                last = event.time();
            }
        }
    }

    @Test
    void anExplanationOfAReusedClOrdIdLeavesOutTheEarlierOrder() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - at: "10:00:00"
              - buy: {id: A, by: FUND, qty: 100, price: "49.50"}
              - cancel: {id: A, by: FUND}
              - cancel: {id: A, by: FUND}        # rejected: too late
              - nextDay: true
              - at: "10:00:00"
              - buy: {id: A, by: FUND, qty: 100, price: "49.60"}
              - expect: {day: "2", orders: {A: NEW}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        List<String> lines = Explainer.explain(result.venue(), result.venue().order("FUND", "A"));
        assertTrue(lines.stream().noneMatch(line -> line.contains("cancel")), lines.toString());
    }

    @Test
    void goodTillDateOrdersCanExpireOnALaterDay() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - at: "10:00:00"
              # Good till 11:00 tomorrow: today's 11:00 is not its expiry.
              - buy: {id: T, by: FUND, qty: 10, price: "49.00", tif: GTD, expire: "11:00:00", expireDay: 2}
              # Good till the end of tomorrow's session (a date with no time).
              - buy: {id: E, by: FUND, qty: 10, price: "48.00", tif: GTD, expireDay: 2}
              # Good till the end of today's session.
              - buy: {id: D, by: FUND, qty: 10, price: "47.00", tif: GTD, expireDay: 1}
              - at: "11:00:00"
              - expect: {orders: {T: {status: NEW, expire: "11:00:00", expireDay: 2}, E: NEW, D: NEW}}
              - nextDay: true
              - expect: {orders: {T: NEW, E: NEW, D: EXPIRED}}
              - at: "11:00:00"
              - expect: {orders: {T: EXPIRED, E: NEW}}
              - at: "16:05:00"
              - expect: {orders: {E: EXPIRED}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        OrderView endOfDay = result.venue().order("FUND", "E");
        // D expired at day 1's close, like a day order; E at day 2's.
        List<Event> expired = result.venue().events().stream()
            .filter(e -> e instanceof Event.OrderCancelled c && c.reason() == CancelReason.EXPIRED).toList();
        assertEquals(List.of(LocalTime.of(16, 5), LocalTime.of(11, 0), LocalTime.of(16, 5)),
            expired.stream().map(Event::time).toList());
        assertTrue(Explainer.explain(result.venue(), endOfDay).stream().anyMatch(line -> line.contains("end of day 2")),
            Explainer.explain(result.venue(), endOfDay).toString());

        String base = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - nextDay: true
            """;
        ScenarioRunner.Result late = ScenarioRunner.run(ScenarioParser.parse(base
            + "  - buy: {id: X, by: FUND, qty: 10, price: \"49.00\", tif: GTD, expireDay: 1}\n"
            + "  - buy: {id: Y, by: FUND, qty: 10, price: \"49.00\", expireDay: 3}\n", null));
        assertTrue(late.passed(), late.failures() + " " + late.error());
        assertEquals(List.of("Expire day 1 is before today, day 2", "Only good-till-date orders take an expire time or date"),
            late.venue().events().stream().filter(e -> e instanceof Event.OrderRejected)
                .map(e -> ((Event.OrderRejected) e).text()).toList());
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(base
            + "  - buy: {id: X, by: FUND, qty: 10, price: \"49.00\", tif: GTD, expireDay: 0}\n", null));
    }

    @Test
    void anExplanationDoesNotMixUpAuctionsAtTheSameTimeOnDifferentDays() {
        String yaml = """
            venue: {start: "08:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              - buy: {id: Y, by: MM, qty: 100, price: "50.00"}
              - buy: {id: X, by: FUND, qty: 100, price: "50.00", tif: GTC}
              - sell: {id: S, by: ARB, qty: 100, price: "50.00"}
              - at: "09:30:00"
              - expect: {orders: {X: NEW, Y: FILLED}}
              - nextDay: true
              - sell: {id: S2, by: ARB, qty: 100, price: "50.00"}
              - at: "09:30:00"
              - expect: {orders: {X: FILLED}}
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        List<String> lines = Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "X"));
        String dayOne = lines.stream().filter(l -> l.contains("opening auction")).findFirst().orElseThrow();
        assertTrue(dayOne.contains("executable but unfilled"), String.join("\n", lines));
    }

    @Test
    void anInterruptionMustBeShorterThanADay() {
        ScenarioException tooLong = assertThrows(ScenarioException.class, () -> ScenarioParser.parse("""
            instruments: [{symbol: XYZ, reference: "50.00", dynamicRangePercent: 2, interruption: 1440m}]
            steps: []
            """, null));
        assertTrue(tooLong.getMessage().contains("shorter than a day"), tooLong.getMessage());
    }

    @Test
    void theClosingCallTakesOverFromAnInterruption() {
        String yaml = """
            venue: {start: "10:00:00", open: "09:30:00", closingCall: "10:01:00", close: "10:05:00"}
            instruments:
              - {symbol: AAA, reference: "50.00", dynamicRangePercent: 2, staticRangePercent: 10, interruption: 5m}
            steps:
              - sell: {id: S1, by: Y, qty: 100, price: "51.60"}
              - buy: {id: B1, by: X, qty: 100, price: "52.00"}
              - expect: {phase: VOLATILITY_INTERRUPTION}
              - at: "10:01:00"
              - expect: {phase: CLOSING_CALL, noTrades: true}
              # The closing auction's price is still 3.2% from the last price: extended again, then closed.
              - at: "10:05:00"
              - expect:
                  events: [{type: VolatilityInterruption, auction: CLOSING, endsAt: "10:10:00"}]
                  phase: VOLATILITY_INTERRUPTION
              - at: "10:10:00"
              - expect:
                  auction: {auction: CLOSING, price: "51.60", volume: 100}
                  phase: CLOSED
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), result.failures().toString());
    }

    @Test
    void aRejectedRequoteDoesNotLeaveUntrackedQuotesBehind() {
        // The maker may not send orders over 6; replacing a partly filled quote to cumQty + size soon fails.
        String yaml = """
            venue: {start: "09:31:00"}
            instruments: [{symbol: AAA, reference: "10.00"}]
            participants: [{id: FLOW-MM-AAA, maxOrderQty: 6}]
            flows: [{symbol: AAA, every: 1s, levels: 2, lots: [1, 5], takers: 1, volatility: 1}]
            steps:
              - at: "09:45:00"
            """;
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.passed(), String.valueOf(result.error()));
        assertTrue(result.venue().events().stream().anyMatch(e -> e instanceof Event.CancelRejected),
            "the scenario must actually hit rejected replaces");
        long working = result.venue().orders().stream()
            .filter(o -> o.participant().equals("FLOW-MM-AAA") && o.leavesQty() > 0).count();
        assertTrue(working <= 4, "the maker should have at most 2 levels × 2 sides working, has " + working);
        assertTrue(result.venue().events().stream().noneMatch(e -> e instanceof Event.Trade t
            && t.buyer().equals(t.seller())), "the maker never trades with itself");
    }

    @Test
    void cancelAllCanBeLimitedToOneInstrumentAndSide() {
        String yaml = """
            venue: {start: "09:31:00"}
            instruments:
              - {symbol: AAA, reference: "10.00"}
              - {symbol: BBB, reference: "20.00"}
            steps:
              - buy:  {id: A1, by: MM, symbol: AAA, qty: 10, price: "9.99"}
              - sell: {id: A2, by: MM, symbol: AAA, qty: 10, price: "10.01"}
              - buy:  {id: B1, by: MM, symbol: BBB, qty: 10, price: "19.99"}
              - cancelAll: {by: MM, symbol: AAA, side: buy, reason: MASS_CANCEL}
              - expect:
                  orders: {A1: CANCELLED, A2: NEW, B1: NEW}
              - cancelAll: {by: MM, symbol: BBB}
              - expect:
                  orders: {A2: NEW, B1: CANCELLED}
            """;
        Scenario original = ScenarioParser.parse(yaml, null);
        assertTrue(ScenarioRunner.run(original).passed());
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("side: \"BUY\""), written);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(written, null)).passed(), written);
        ScenarioRunner.Result unknown = ScenarioRunner.run(ScenarioParser.parse(yaml.replace("symbol: BBB}", "symbol: CCC}"), null));
        assertTrue(unknown.error() != null && unknown.error().contains("CCC"), String.valueOf(unknown.error()));
    }

    @Test
    void marketWideCircuitBreakersHaltEveryInstrumentOncePerLevel() {
        String head = """
            venue: {start: "10:00:00", circuitBreaker: {index: SPX}}
            instruments:
              - {symbol: SPX, tick: "0.01", reference: "5000.00"}
              - {symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}
            steps:
            """;
        passes(head + """
              - buy: {id: XB, by: MM, symbol: XYZ, qty: 100, price: "49.90"}
              - sell: {id: XS, by: MM, symbol: XYZ, qty: 100, price: "50.10"}
              # The index trades 7% below its previous close: Level 1, every instrument halts for 15 minutes.
              - buy: {id: I1, by: MM, symbol: SPX, qty: 1, price: "4650.00"}
              - sell: {id: I2, by: FUND, symbol: SPX, qty: 1, price: "4650.00"}
              - expect:
                  trades: [{symbol: SPX, price: "4650.00"}]
                  phase: {SPX: HALTED, XYZ: HALTED}
                  events:
                    - {type: MarketWideHalt, level: 1, index: SPX, price: "4650.00", previousClose: "5000.00", endsAt: "10:15:00"}
                    - {type: PhaseChanged, symbol: SPX, phase: HALTED}
                    - {type: PhaseChanged, symbol: XYZ, phase: HALTED}
              # Orders collect during the halt; at its end each instrument re-opens through an auction.
              - {at: "10:05:00", buy: {id: XB2, by: FUND, symbol: XYZ, qty: 100, price: "50.10"}}
              - expect: {noTrades: true}
              - at: "10:15:00"
              - expect:
                  phase: {SPX: CONTINUOUS, XYZ: CONTINUOUS}
                  auction: {XYZ: {auction: REOPENING, price: "50.10", volume: 100}}
                  events: [{type: PriceBand, symbol: XYZ, reference: "50.10"}]
              # Level 1 halts once a day: a lower index halts again only at Level 2 (13%).
              - buy: {id: I3, by: MM, symbol: SPX, qty: 1, price: "4400.00"}
              - sell: {id: I4, by: FUND, symbol: SPX, qty: 1, price: "4400.00"}
              - expect: {phase: {SPX: CONTINUOUS, XYZ: CONTINUOUS}}
              - {at: "10:20:00", buy: {id: I5, by: MM, symbol: SPX, qty: 1, price: "4350.00"}}
              - sell: {id: I6, by: FUND, symbol: SPX, qty: 1, price: "4300.00"}
              - expect:
                  phase: {XYZ: HALTED}
                  events: [{type: MarketWideHalt, level: 2, price: "4350.00", endsAt: "10:35:00"}]
              # Level 3 (20%) halts for the rest of the day, also after 3:25 p.m.: no closing auction.
              - at: "15:30:00"
              - buy: {id: I7, by: MM, symbol: SPX, qty: 1, price: "4000.00"}
              - sell: {id: I8, by: FUND, symbol: SPX, qty: 1, price: "4000.00"}
              - expect:
                  phase: {SPX: HALTED, XYZ: HALTED}
                  events: [{type: MarketWideHalt, level: 3, price: "4000.00", endsAt: null}]
              - buy: {id: XB3, by: FUND, symbol: XYZ, qty: 100, price: "60.00"}
              - at: "16:05:00"
              - expect:
                  noTrades: true
                  phase: {SPX: CLOSED, XYZ: CLOSED}
                  orders: {XB3: EXPIRED, XS: FILLED}
                  stats: {XYZ: {close: null}}
              # The next day starts from the last trades, with no halt reached yet.
              - nextDay: true
              - at: "10:00:00"
              - expect: {phase: {SPX: CONTINUOUS, XYZ: CONTINUOUS}}
            """);
        // Level 1 and 2 halt only up to and including 3:25 p.m. (35 minutes before the end of
        // continuous trading). The trigger is not rounded: 6.99% is not Level 1.
        passes("""
            venue: {start: "15:25:00", circuitBreaker: {index: SPX}}
            instruments: [{symbol: SPX, tick: "0.01", reference: "5000.01"}]
            steps:
              - buy: {id: I1, by: MM, qty: 1, price: "4650.01"}
              - sell: {id: I2, by: FUND, qty: 1, price: "4650.01"}
              - expect: {phase: CONTINUOUS, trades: [{price: "4650.01"}]}
              - buy: {id: I3, by: MM, qty: 1, price: "4650.00"}
              - sell: {id: I4, by: FUND, qty: 1, price: "4650.00"}
              - expect: {phase: HALTED, events: [{type: MarketWideHalt, level: 1, endsAt: "15:40:00"}]}
            """);
        passes("""
            venue: {start: "15:25:00.001", circuitBreaker: {index: SPX}}
            instruments: [{symbol: SPX, tick: "0.01", reference: "5000.00"}]
            steps:
              - buy: {id: I1, by: MM, qty: 1, price: "4300.00"}
              - sell: {id: I2, by: FUND, qty: 1, price: "4300.00"}
              - expect: {phase: CONTINUOUS, trades: [{price: "4300.00"}]}
            """);
        // An opening print that far down halts the market before instruments open: they open after it.
        passes("""
            venue: {start: "09:00:00", circuitBreaker: {index: SPX}}
            instruments:
              - {symbol: SPX, tick: "0.01", reference: "5000.00"}
              - {symbol: XYZ, tick: "0.01", reference: "50.00"}
            steps:
              - buy: {id: I1, by: MM, symbol: SPX, qty: 1, price: "4600.00"}
              - sell: {id: I2, by: FUND, symbol: SPX, qty: 1, price: "4600.00"}
              - buy: {id: X1, by: MM, symbol: XYZ, qty: 100, price: "50.00", tif: AT_THE_OPEN}
              - sell: {id: X2, by: FUND, symbol: XYZ, qty: 200, price: "50.00"}
              - at: "09:30:00"
              - expect:
                  trades: [{symbol: SPX, price: "4600.00"}]
                  phase: {XYZ: HALTED}
                  events: [{type: MarketWideHalt, level: 1, endsAt: "09:45:00"}]
              # Its opening auction is still to come: at-the-open orders are still accepted.
              - {at: "09:31:00", buy: {id: X3, by: FUND2, symbol: XYZ, qty: 100, price: "50.00", tif: AT_THE_OPEN}}
              - expect: {orders: {X3: NEW}}
              - at: "09:45:00"
              - expect:
                  auction: {XYZ: {auction: OPENING, price: "50.00", volume: 200}}
                  stats: {XYZ: {open: "50.00"}}
                  orders: {X3: FILLED}
            """);
        // After a Level 3 halt no auction follows, so no indicative price is published; orders that
        // crossed during it open through an auction the next day, even when that day starts after the open.
        Scenario level3 = ScenarioParser.parse("""
            venue: {start: "10:00:00", circuitBreaker: {index: SPX}}
            instruments:
              - {symbol: SPX, tick: "0.01", reference: "5000.00"}
              - {symbol: XYZ, tick: "0.01", reference: "50.00"}
            steps:
              - marketWideHalt: 3
              - buy: {id: B, by: FUND, symbol: XYZ, qty: 10, price: "51.00", tif: GTC}
              - sell: {id: S, by: MM, symbol: XYZ, qty: 10, price: "49.00", tif: GTC}
              - at: "16:05:00"
              - expect: {noTrades: true, phase: {XYZ: CLOSED}}
              - nextDay: true
              - expect:
                  phase: {XYZ: CONTINUOUS}
                  auction: {XYZ: {auction: OPENING, price: "50.00", volume: 10}}
                  orders: {B: FILLED, S: FILLED}
            """, null);
        ScenarioRunner.Result result = ScenarioRunner.run(level3);
        assertTrue(result.passed(), result.failures() + " " + result.error());
        boolean halted = false;
        for (Event event : result.venue().events()) {
            if (event instanceof Event.MarketWideHalt) halted = true;
            if (event instanceof Event.DayStarted) halted = false;
            assertFalse(halted && event instanceof Event.AuctionIndication, "indication during a Level 3 halt: " + event);
        }
    }

    @Test
    void marketCollarsCancelTheRestAndLimitProtectionRejectsOrdersPricedThroughTheMarket() {
        // Nasdaq: market orders trade at most $0.25 or 5% from the best price on arrival; limit
        // orders more than $0.50 or 10% through the best offer (bid) are rejected.
        passes("""
            venue: {start: "10:00:00", open: "09:30:00", priceProtection: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - sell: {id: S1, by: MM, qty: 100, price: "50.00"}
              - sell: {id: S2, by: MM, qty: 100, price: "52.00"}
              - sell: {id: S3, by: MM, qty: 100, price: "52.50"}
              - sell: {id: S4, by: MM, qty: 100, price: "53.00"}
              - buy: {id: M1, by: A, qty: 400}
              - expect:
                  trades: [{price: "50.00", qty: 100}, {price: "52.00", qty: 100}, {price: "52.50", qty: 100}]
                  orders: {M1: {status: CANCELLED, cum: 300}, S4: NEW}
                  events: [{type: OrderCancelled, clOrdId: M1, reason: MARKET_COLLAR, cancelledQty: 100}]
              # A fill-or-kill market order that cannot fill inside its collar does not trade at all.
              - sell: {id: S5, by: MM, qty: 200, price: "60.00"}
              - buy: {id: M2, by: A, qty: 200, tif: FOK}
              - expect:
                  noTrades: true
                  events: [{type: OrderCancelled, clOrdId: M2, reason: MARKET_COLLAR, cancelledQty: 200}]
              # The best offer is 53.00: buys up to 58.30 are accepted, above that rejected.
              - buy: {id: L1, by: A, qty: 10, price: "58.30"}
              - buy: {id: L2, by: A, qty: 10, price: "58.31"}
              - buy: {id: R1, by: A, qty: 10, price: "40.00"}
              - amend: {id: R1, by: A, price: "60.00"}
              - expect:
                  trades: [{price: "53.00", qty: 10}]
                  rejects: [{id: L2, code: PRICE_PROTECTION, text: "Buy price 58.31 is more than 5.30 (the greater of 10% and 0.50) above the best offer 53.00: limit order price protection allows up to 58.30"}]
                  events: [{type: CancelRejected, responseTo: REPLACE, code: PRICE_PROTECTION}]
                  orders: {R1: {status: NEW, price: "40.00"}}
              # With no offer there is nothing to measure from, so no check.
              - cancelAll: {by: MM}
              - buy: {id: L3, by: A, qty: 10, price: "99.00"}
              - expect: {orders: {L3: NEW}}
            """);
        // NYSE: at or beyond $0.15 or 10% (up to $25.00) from the best offer; with no offer, from the
        // last trade or the previous close. Market orders are not collared here.
        passes("""
            venue: {start: "10:00:00", open: "09:30:00", priceProtection: NYSE}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "20.00"}]
            steps:
              - buy: {id: B1, by: A, qty: 10, price: "22.00"}
              - buy: {id: B2, by: A, qty: 10, price: "21.99"}
              - sell: {id: S1, by: MM, qty: 10, price: "20.00"}
              - sell: {id: S2, by: MM, qty: 10, price: "30.00"}
              - buy: {id: M1, by: A, qty: 10}
              - expect:
                  rejects: [{id: B1, code: PRICE_PROTECTION, text: "Buy price 22.00 is 2.00 (the greater of 10% and 0.15) or more above the previous close 20.00: limit order price protection allows up to 21.99"}]
                  trades: [{price: "21.99", qty: 10}, {price: "30.00", qty: 10}]
            """);
    }

    @Test
    void oddLotsTradeAsUsualButTheQuoteAddsUpToARoundLot() {
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", roundLot: US}]
            steps:
              # 25 at 50.00, 25 at 49.99 and 50 at 49.98 are quoted as 100 at 49.98 (Nasdaq Rule 4756(c)(2)).
              - buy: {id: B1, by: MM, qty: 25, price: "50.00"}
              - buy: {id: B2, by: MM, qty: 25, price: "49.99"}
              - buy: {id: B3, by: MM, qty: 57, price: "49.98"}
              - sell: {id: A1, by: MM, qty: 30, price: "50.03"}
              - sell: {id: A2, by: MM, qty: 100, price: "50.10"}
              - expect:
                  events: [{type: BookTop, bidPrice: "49.98", bidQty: 100, askPrice: "50.10", askQty: 100}]
                  book: {bids: [["50.00", 25], ["49.99", 25], ["49.98", 57]], asks: [["50.03", 30], ["50.10", 100]]}
              # A midpoint peg goes by the quote (midpoint 50.04), so it takes the odd lot offered inside it.
              - buy: {id: P1, by: ALGO, qty: 10, type: MIDPOINT_PEG}
              - expect:
                  trades: [{price: "50.03", qty: 10}]
                  orders: {P1: FILLED, A1: {status: PARTIALLY_FILLED, leaves: 20}}
              # Under the short sale price test the bid to stay above is the quote's, 49.98: a short sale
              # priced at it rests at 49.99, and so trades with the odd lots bid above that.
              - restrictShortSales: XYZ
              - sell: {id: S1, by: ALGO, qty: 60, price: "49.98", short: true}
              - expect:
                  events: [{type: OrderRepriced, clOrdId: S1, price: "49.99"}]
                  trades: [{price: "50.00", qty: 25}, {price: "49.99", qty: 25}]
                  orders: {S1: {status: PARTIALLY_FILLED, leaves: 10, price: "49.99"}}
            """);
        // The tier goes by the reference price; a round lot must be whole lots.
        assertEquals(40, ScenarioParser.parse("""
            instruments: [{symbol: XYZ, tick: "0.01", reference: "400.00", roundLot: US}]
            steps: []
            """, null).config().instruments().get(0).roundLot());
        for (String bad : List.of("roundLot: 15, lot: 10", "roundLot: 0", "roundLot: 2.5", "roundLot: odd")) {
            assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
                "instruments: [{symbol: XYZ, tick: \"0.01\", " + bad + "}]\nsteps: []\n", null), bad);
        }
    }

    @Test
    void aMassQuoteSetsEachSideAndAnUpdateKeepsPriorityOnlyIfItDoesNotGrow() {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entries: [{symbol: XYZ, id: E1, bid: "49.90", bidSize: 100, offer: "50.10", offerSize: 100}]}
              - buy: {id: B1, by: OTHER, qty: 50, price: "49.90"}
              - expect:
                  events: [{type: QuoteAcknowledged, by: MM, quoteId: Q1}]
                  orders: {"MM/Q1:E1:B": {status: NEW, leaves: 100, price: "49.90"}, "MM/Q1:E1:S": NEW, B1: {ahead: 100}}
              # Same price, less size: the same order keeps its place; the offer, not named, stays.
              - quote: {by: MM, id: Q2, entry: E1, symbol: XYZ, bid: "49.90", bidSize: 60}
              - expect:
                  orders: {"MM/Q2:E1:B": {leaves: 60, ahead: 0}, B1: {ahead: 60}, "MM/Q1:E1:S": {status: NEW, leaves: 100}}
              # More size: to the back of the queue.
              - quote: {by: MM, id: Q3, entry: E1, symbol: XYZ, bid: "49.90", bidSize: 80}
              - expect:
                  orders: {B1: {ahead: 0}, "MM/Q3:E1:B": {leaves: 80, ahead: 50}}
              - sell: {id: T1, by: TAKER, qty: 60, price: "49.90"}
              # The size is the new open quantity, whatever has traded: 40 more, as T7's quote entry.
              - quote: {by: MM, id: Q4, entry: E1, symbol: XYZ, bid: "49.90", bidSize: 40}
              - expect:
                  orders: {"MM/Q4:E1:B": {status: PARTIALLY_FILLED, cum: 10, leaves: 40}}
              # Size 0 withdraws a side.
              - quote: {by: MM, id: Q5, entry: E1, symbol: XYZ, bid: "49.90", bidSize: 0}
              - expect:
                  orders: {"MM/Q4:E1:B": CANCELLED, "MM/Q1:E1:S": NEW}
              # A crossed entry is rejected and withdraws the quotes it names.
              - quote: {by: MM, id: Q6, entry: E1, symbol: XYZ, bid: "50.20", bidSize: 10, offer: "50.20", offerSize: 10}
              - expect:
                  orders: {"MM/Q1:E1:S": CANCELLED}
              # A side that would trade with the participant's own quote withdraws that quote first.
              - quote: {by: MM, id: Q7, entry: E1, symbol: XYZ, bid: "49.80", bidSize: 10, offer: "50.00", offerSize: 10}
              - quote: {by: MM, id: Q8, entry: E1, symbol: XYZ, bid: "50.00", bidSize: 10}
              - expect:
                  noTrades: true
                  events: [{type: OrderCancelled, by: MM, reason: SELF_TRADE}]
                  orders: {"MM/Q7:E1:S": CANCELLED, "MM/Q8:E1:B": {status: NEW, price: "50.00"}}
              # A side the venue refuses (off the tick) rejects the entry and withdraws that side.
              - quote: {by: MM, id: Q9, entry: E1, symbol: XYZ, bid: "50.005", bidSize: 10}
              - expect:
                  orders: {"MM/Q8:E1:B": CANCELLED}
              - quote: {by: MM, id: Q10, entries: [{symbol: XYZ, id: E1, bid: "49.50", bidSize: 10, offer: "50.50", offerSize: 10},
                                                     {symbol: NOPE, id: E2, bid: "1.00", bidSize: 1}]}
              - cancelQuotes: MM
              - expect:
                  orders: {"MM/Q10:E1:B": CANCELLED, "MM/Q10:E1:S": CANCELLED}
            """, null));
        assertTrue(result.passed(), result.failures() + " " + result.error());
        Map<String, List<String>> acks = new LinkedHashMap<>();
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.QuoteAcknowledged ack) {
                acks.put(ack.quoteId(), ack.entries().stream()
                    .map(r -> r.entryId() + " " + (r.accepted() ? "accepted" : r.code().name())).toList());
            }
        }
        assertEquals(List.of("E1 CROSSED_QUOTE"), acks.get("Q6"));
        assertEquals(List.of("E1 INVALID_TICK"), acks.get("Q9"));
        assertEquals(List.of("E1 accepted", "E2 UNKNOWN_SYMBOL"), acks.get("Q10"));
        assertEquals(List.of("E1 accepted"), acks.get("Q8"));
    }

    @Test
    void oddLotTradesCountInVolumeOnly() {
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", roundLot: 100}]
            steps:
              - buy: {id: B1, by: MM, qty: 100, price: "50.00"}
              - sell: {id: S1, by: MM2, qty: 100, price: "50.00"}
              - buy: {id: ST, by: ALGO, qty: 10, stop: "54.00"}
              # An odd lot at 55.00: volume, but not the last price or the high, and it triggers no stop.
              - sell: {id: S2, by: MM2, qty: 20, price: "55.00"}
              - buy: {id: B2, by: MM, qty: 20, price: "55.00"}
              - expect:
                  stats: {last: "50.00", high: "50.00", volume: 120, trades: 2}
                  orders: {ST: NEW}
              # A mixed lot (150) is a regular print; an odd lot 12% down does not start the price test.
              - sell: {id: S3, by: MM2, qty: 150, price: "51.00"}
              - buy: {id: B3, by: MM, qty: 150, price: "51.00"}
              - sell: {id: S4, by: MM2, qty: 10, price: "44.00"}
              - buy: {id: B4, by: MM, qty: 10, price: "44.00"}
              - expect:
                  stats: {last: "51.00", low: "50.00", volume: 280}
              # A closing auction of 30 shares sets no official close: the next day's previous close is 51.00.
              - buy: {id: C1, by: MM, qty: 30, price: "60.00", tif: ATC}
              - sell: {id: C2, by: MM2, qty: 30, price: "60.00", tif: ATC}
              - at: "16:10:00"
                expect:
                  auction: {XYZ: {price: "60.00", volume: 30}}
                  stats: {close: null, last: "51.00", volume: 310}
              - nextDay: true
              - {at: "10:00:00", buy: {id: D1, by: MM, qty: 100, price: "45.90"}}
              - sell: {id: D2, by: MM2, qty: 100, price: "45.90"}
              - expect:
                  events: [{type: ShortSaleRestricted, symbol: XYZ, price: "45.90", previousClose: "51.00"}]
            """);
    }

    @Test
    void shortSalesUnderThePriceTestTakeOddLotsAboveTheQuotedBidFirst() {
        // An IOC or FOK short sale at the quoted bid may still trade with an odd lot bid above it.
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "10.00", roundLot: 100}]
            steps:
              - buy: {id: B1, by: MM, qty: 50, price: "10.05"}
              - buy: {id: B2, by: MM, qty: 100, price: "10.00"}
              - restrictShortSales: XYZ
              - sell: {id: S2, by: ALGO, qty: 60, price: "10.00", short: true, tif: IOC}
              - sell: {id: S3, by: ALGO, qty: 10, price: "10.00", short: true, tif: FOK}
              - expect:
                  events:
                    - {type: OrderRepriced, clOrdId: S2, price: "10.01"}
                    - {type: OrderCancelled, clOrdId: S2, reason: IOC_REMAINDER}
                    - {type: OrderCancelled, clOrdId: S3, reason: SHORT_SALE_PRICE_TEST}
                  trades: [{price: "10.05", qty: 50}]
            """);
        // A short sale moved down to the new bid crosses an odd lot: it trades with it before any peg moves.
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "10.00", roundLot: 100}]
            steps:
              - buy: {id: B2, by: MM, qty: 100, price: "10.10"}
              - buy: {id: B1, by: MM, qty: 50, price: "10.04"}
              - buy: {id: B4, by: MM, qty: 100, price: "9.50"}
              - sell: {id: A1, by: MM, qty: 100, price: "10.12"}
              - restrictShortSales: XYZ
              - sell: {id: S1, by: ALGO, qty: 50, price: "9.00", short: true}
              - buy: {id: P1, by: PEG, qty: 50, type: MIDPOINT_PEG, price: "10.03"}
              - cancel: {id: B2, by: MM}
              - expect:
                  trades: [{price: "10.04", qty: 50}]
                  orders: {S1: FILLED, B1: FILLED, P1: NEW}
            """);
    }

    @Test
    void riskLimitsRejectLargeDuplicateAndRestrictedOrders() {
        passes("""
            venue: {start: "10:00:00", open: "09:30:00"}
            participants:
              - {id: ALGO, risk: {maxOrderNotional: "10000", maxDuplicates: 2, duplicateWindow: 1s, restrictedSymbols: [ABC]}}
            instruments:
              - {symbol: XYZ, tick: "0.01", reference: "50.00"}
              - {symbol: ABC, tick: "0.01", reference: "10.00"}
            steps:
              - buy: {id: N1, by: ALGO, symbol: XYZ, qty: 200, price: "50.00"}
              - buy: {id: N2, by: ALGO, symbol: XYZ, qty: 201, price: "50.00"}
              - buy: {id: M1, by: ALGO, symbol: XYZ, qty: 300}
              - buy: {id: R1, by: ALGO, symbol: ABC, qty: 1, price: "10.00"}
              - buy: {id: D1, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}
              - buy: {id: D2, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}
              - buy: {id: D3, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}
              - buy: {id: D4, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}
              - {at: "10:00:00.900", buy: {id: D5, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}}
              - {at: "10:00:02", buy: {id: D6, by: ALGO, symbol: XYZ, qty: 10, price: "49.00"}}
              - expect:
                  rejects:
                    - {id: N2, code: EXCEEDS_MAX_NOTIONAL, text: "Order notional 10050.00 exceeds the limit of 10000"}
                    - {id: M1, code: EXCEEDS_MAX_NOTIONAL, text: "Order notional 15000.00 (at 50.00) exceeds the limit of 10000"}
                    - {id: R1, code: RESTRICTED_SYMBOL, text: "ABC is on ALGO's restricted list"}
                    - {id: D4, code: DUPLICATE_ORDER, text: "Duplicate 3 in a row (same symbol, side, order type, prices and quantity within 1 second): at most 2 allowed"}
                    - {id: D5, code: DUPLICATE_ORDER}
                  orders: {N1: NEW, D1: NEW, D2: NEW, D3: NEW, D6: NEW}
            """);
    }

    @Test
    void aCreditLimitBreachBlocksOrderEntryAndCancelsOpenOrders() {
        passes("""
            venue: {start: "10:00:00", open: "09:30:00"}
            participants:
              - {id: ALGO, risk: {creditLimit: "10000", cancelOnBreach: true}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: B1, by: ALGO, qty: 100, price: "50.00"}
              - buy: {id: B2, by: ALGO, qty: 100, price: "51.00"}
              - amend: {id: B1, by: ALGO, qty: 201}
              - expect:
                  rejects: [{id: B2, code: CREDIT_LIMIT, text: "Exposure 10100.00 (open orders and today's executions 5000.00, plus 5100.00) would exceed the credit limit of 10000"}]
                  events: [{type: CancelRejected, responseTo: REPLACE, code: CREDIT_LIMIT}]
              # Executions count instead of the open order they fill.
              - sell: {id: S1, by: MM, qty: 100, price: "50.00"}
              - buy: {id: B3, by: ALGO, qty: 80, price: "52.00"}
              # A market order has no open notional, but its execution takes the exposure over the limit.
              - sell: {id: S2, by: MM, qty: 200, price: "60.00"}
              - buy: {id: MKT, by: ALGO, qty: 100}
              - expect:
                  orders: {B3: CANCELLED, MKT: FILLED}
                  events:
                    - {type: ParticipantBlocked, participant: ALGO, reason: CREDIT_LIMIT, exposure: "15160.00", limit: "10000"}
                    - {type: OrderCancelled, clOrdId: B3, reason: RISK_LIMIT}
              - buy: {id: B4, by: ALGO, qty: 1, price: "50.00"}
              - expect:
                  rejects: [{id: B4, code: BLOCKED, text: "Order entry is blocked for ALGO: its credit limit was breached; cancels are still accepted"}]
              # Still over the limit: unblocking blocks again at once. The next day executions start afresh.
              - unblock: ALGO
              - expect: {events: [{type: ParticipantUnblocked, participant: ALGO}, {type: ParticipantBlocked, reason: CREDIT_LIMIT}]}
              - nextDay: true
              - unblock: {by: ALGO}
              - {at: "10:00:00", buy: {id: B5, by: ALGO, qty: 100, price: "50.00"}}
              - expect: {orders: {B5: NEW}}
            """);
    }

    @Test
    void creditChecksSettleAtEachEventAndValueOrdersWhereTheyWouldTrade() {
        passes("""
            venue: {start: "09:00:00"}
            participants:
              - {id: ALGO, risk: {creditLimit: "5300", cancelOnBreach: true}}
              - {id: PEG, risk: {creditLimit: "4800"}}
              - {id: SELLER, risk: {creditLimit: "5000"}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              # A breach in the opening auction blocks at the open, not at the end of a long advance.
              - sell: {id: MS, by: MM, qty: 100, price: "50.00"}
              - buy: {id: MKT, by: ALGO, qty: 100}
              - buy: {id: L1, by: ALGO, qty: 10, price: "40.00", tif: GTC}
              - at: "16:10:00"
                expect:
                  orders: {MKT: FILLED, L1: CANCELLED}
                  events:
                    - {type: ParticipantBlocked, time: "09:30:00", participant: ALGO, reason: CREDIT_LIMIT, exposure: "5400.00"}
                    - {type: OrderCancelled, time: "09:30:00", clOrdId: L1, reason: RISK_LIMIT}
              - nextDay: true
              # A peg is valued where it would be pegged, on entry and on replace (at 50.00, not 45.00 or nothing).
              - {at: "10:00:00", buy: {id: MB, by: MM, qty: 100, price: "49.00"}}
              - sell: {id: MS2, by: MM, qty: 100, price: "51.00"}
              - buy: {id: P1, by: PEG, qty: 90, type: MIDPOINT_PEG, price: "45.00"}
              - amend: {id: P1, by: PEG, qty: 100, price: "55.00"}
              - buy: {id: P2, by: PEG, qty: 100, type: MIDPOINT_PEG}
              - expect:
                  orders: {P1: {status: NEW, qty: 90}}
                  events: [{type: CancelRejected, responseTo: REPLACE, code: CREDIT_LIMIT}]
                  rejects: [{id: P2, code: CREDIT_LIMIT, text: "Exposure 9050.00 (open orders and today's executions 4050.00, plus 5000.00) would exceed the credit limit of 4800"}]
              # A marketable sell trades at the bid above its limit, so it is valued there.
              - cancel: {id: MS2, by: MM}
              - buy: {id: MB2, by: MM, qty: 100, price: "54.00"}
              - sell: {id: S1, by: SELLER, qty: 100, price: "48.00", short: exempt}
              - expect:
                  rejects: [{id: S1, code: CREDIT_LIMIT, text: "Exposure 5400.00 (open orders and today's executions 0, plus 5400.00) would exceed the credit limit of 5000"}]
            """);
    }

    @Test
    void sellsThatDoNotMeetTheBookAreValuedWhereTheyAreBooked() {
        // A market-on-close sell (and in the pre-market a regular-hours one) waits off the book, so the
        // bid above its limit does not count: the order is valued at its limit, and making it smaller is fine.
        for (String hours : List.of("venue: {start: \"10:00:00\"}\n", "venue: {start: \"05:00:00\", preMarket: \"04:00:00\"}\n")) {
            boolean pre = hours.contains("preMarket");
            passes(hours + """
                participants: [{id: ALGO, risk: {creditLimit: "2000"}}]
                instruments: [{symbol: XYZ, tick: "0.01", reference: "15.00"}]
                steps:
                  - buy: {id: MB, by: MM, qty: 100, price: "20.00", extendedHours: true}
                  - sell: {id: S1, by: ALGO, qty: 100, price: "10.00", tif: %s}
                  - buy: {id: B1, by: ALGO, qty: 90, price: "10.00", extendedHours: true}
                  - amend: {id: S1, by: ALGO, qty: 60}
                  - expect:
                      rejects: []
                      orders: {S1: {status: NEW, qty: 60}, B1: NEW}
                """.formatted(pre ? "DAY" : "ATC"));
        }
        // Under the short sale price test a short sale is booked a tick above the bid: valued there,
        // it is rejected rather than accepted and then blocking its owner.
        passes("""
            venue: {start: "10:00:00"}
            participants: [{id: ALGO, risk: {creditLimit: "2000"}}]
            instruments: [{symbol: XYZ, tick: "0.01", reference: "20.00"}]
            steps:
              - restrictShortSales: XYZ
              - buy: {id: MB, by: MM, qty: 100, price: "20.00"}
              - sell: {id: S1, by: ALGO, qty: 100, price: "10.00", short: true}
              - expect:
                  rejects: [{id: S1, code: CREDIT_LIMIT, text: "Exposure 2001.00 (open orders and today's executions 0, plus 2001.00) would exceed the credit limit of 2000"}]
            """);
    }

    @Test
    void aKillSwitchBlockThatBecomesABreachIsReportedAndRiskSettingsAreChecked() {
        passes("""
            venue: {start: "09:00:00"}
            participants:
              - {id: ALGO, risk: {creditLimit: "4000"}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "5.00"}]
            steps:
              - sell: {id: MS, by: MM, qty: 900, price: "5.00"}
              - buy: {id: MKT, by: ALGO, qty: 900}
              - block: ALGO
              - at: "09:30:00"
                expect:
                  orders: {MKT: FILLED}
                  events:
                    - {type: ParticipantBlocked, time: "09:00:00", participant: ALGO, reason: KILL_SWITCH}
                    - {type: ParticipantBlocked, time: "09:30:00", participant: ALGO, reason: CREDIT_LIMIT, exposure: "4500.00"}
            """);
        passes("""
            venue: {start: "10:00:00"}
            participants:
              - {id: ALGO, risk: {maxOrderNotional: "1000", maxDuplicates: 1, duplicateWindow: "15:00:00"}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "10.00"}]
            steps:
              # Already over the limit (the last trade went up): it may still be made smaller, not larger.
              - buy: {id: S1, by: ALGO, qty: 95, stop: "30.00"}
              - buy: {id: M1, by: MM, qty: 10, price: "11.00"}
              - sell: {id: M2, by: MM2, qty: 10, price: "11.00"}
              - amend: {id: S1, by: ALGO, qty: 93}
              - expect: {orders: {S1: {status: NEW, qty: 93}}}
              - amend: {id: S1, by: ALGO, qty: 100}
              - expect: {events: [{type: CancelRejected, responseTo: REPLACE, code: EXCEEDS_MAX_NOTIONAL}]}
              # A window past midnight does not wrap around; stop orders at other stop prices are not duplicates.
              - buy: {id: D1, by: ALGO, qty: 1, price: "9.00"}
              - buy: {id: D2, by: ALGO, qty: 1, price: "9.00"}
              - buy: {id: D3, by: ALGO, qty: 1, price: "9.00"}
              - buy: {id: T1, by: ALGO, qty: 5, stop: "60.00"}
              - buy: {id: T2, by: ALGO, qty: 5, stop: "61.00"}
              - buy: {id: T3, by: ALGO, qty: 5, stop: "62.00"}
              - expect:
                  rejects: [{id: D3, code: DUPLICATE_ORDER}]
                  orders: {T1: NEW, T2: NEW, T3: NEW}
            """);
        String base = """
            venue: {start: "10:00:00", autoRegister: false}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants:
            """;
        for (String bad : List.of("- {id: ALGO, risk: {maxDuplicates: 2.7}}", "- {id: ALGO, risk: {cancelOnBreach: \"yes\"}}",
            "- {id: ALGO, risk: {restrictedSymbols: [NOPE]}}")) {
            assertThrows(ScenarioException.class, () -> ScenarioParser.parse(base + "  " + bad + "\nsteps: []\n", null), bad);
        }
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(base + "  - {id: ALGO}\nsteps:\n  - block: {by: ALGO, cancel: \"true\"}\n", null));
        ScenarioRunner.Result typo = ScenarioRunner.run(ScenarioParser.parse(base + "  - {id: ALGO}\nsteps:\n  - block: TYPO\n", null));
        assertEquals("step 1: unknown participant: TYPO", typo.error());
    }

    @Test
    void theKillSwitchBlocksOrderEntryAndCancelsAllButLockedAuctionOrders() {
        passes("""
            venue: {start: "15:45:00", closingCall: "16:00:00", close: "16:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: MOC, by: ALGO, qty: 100, tif: ATC}
              - buy: {id: LIM, by: ALGO, qty: 100, price: "49.00"}
              - buy: {id: LIM2, by: ALGO, qty: 100, price: "48.00"}
              - block: ALGO
              - buy: {id: NEW, by: ALGO, qty: 1, price: "49.00"}
              - amend: {id: LIM, by: ALGO, qty: 50}
              - cancel: {id: LIM2, by: ALGO}
              - expect:
                  events:
                    - {type: ParticipantBlocked, participant: ALGO, reason: KILL_SWITCH}
                    - {type: CancelRejected, responseTo: REPLACE, code: BLOCKED}
                  rejects: [{id: NEW, code: BLOCKED, text: "Order entry is blocked for ALGO by the kill switch; cancels are still accepted"}]
                  orders: {MOC: NEW, LIM: {status: NEW, qty: 100}, LIM2: CANCELLED}
              # Past the cancel cutoff the market-on-close order stays; the rest is cancelled.
              - {at: "15:51:00", block: {by: ALGO, cancel: true}}
              - expect:
                  orders: {MOC: NEW, LIM: CANCELLED}
                  events: [{type: OrderCancelled, clOrdId: LIM, reason: KILL_SWITCH}]
              - unblock: ALGO
              - buy: {id: AGAIN, by: ALGO, qty: 1, price: "49.00"}
              - expect: {orders: {AGAIN: NEW}}
            """);
    }

    @Test
    void priceProtectionYieldsToTighterLimitsAndKeepsBackgroundFlowAccepted() {
        // A Limit Up-Limit Down band (52.50) tighter than the collar (60.00) decides, for a market
        // order and a fill-or-kill one; so does a price range, which interrupts trading.
        passes("""
            venue: {start: "10:00:00", priceProtection: {marketCollar: {percent: 20}}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - sell: {id: A1, by: MM, qty: 100, price: "50.00"}
              - sell: {id: A2, by: MM, qty: 100, price: "61.00"}
              - buy: {id: M1, by: F, qty: 200}
              - expect: {events: [{type: OrderCancelled, clOrdId: M1, reason: PRICE_BAND}]}
              - sell: {id: A3, by: MM, qty: 100, price: "50.00"}
              - buy: {id: M2, by: F, qty: 200, tif: FOK}
              - expect: {events: [{type: OrderCancelled, clOrdId: M2, reason: PRICE_BAND}]}
            """);
        passes("""
            venue: {start: "10:00:00", priceProtection: {marketCollar: {percent: 20}}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", dynamicRangePercent: 2}]
            steps:
              - sell: {id: A1, by: MM, qty: 100, price: "50.00"}
              - sell: {id: A2, by: MM, qty: 100, price: "61.00"}
              - buy: {id: M1, by: F, qty: 200}
              - expect: {phase: VOLATILITY_INTERRUPTION, orders: {M1: {status: PARTIALLY_FILLED, cum: 100}}}
            """);
        // The background market maker does not quote prices the protection would reject.
        passes("""
            venue: {start: "10:00:00", priceProtection: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            flows:
              - {symbol: XYZ, seed: 1, every: 5s, takers: 0}
            steps:
              - at: "10:00:06"
              - sell: {id: DUMP, by: FUND, qty: 100000, price: "45.00"}
              - at: "10:00:20"
              - expect: {rejects: []}
            """);
        // NYSE's percentage goes by the reference price: 10% of the 24.00 offer, though the previous close is 26.00.
        // A percent-only band says so, and the price allowed is on the tick grid.
        passes("""
            venue: {start: "10:00:00", priceProtection: NYSE}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "26.00"}]
            steps:
              - buy: {id: B0, by: MM, qty: 100, price: "23.00"}
              - sell: {id: S1, by: MM, qty: 100, price: "24.00"}
              - buy: {id: B1, by: A, qty: 10, price: "26.39", tif: IOC}
              - buy: {id: B2, by: A, qty: 10, price: "26.40", tif: IOC}
              - expect:
                  trades: [{price: "24.00", qty: 10}]
                  rejects: [{id: B2, code: PRICE_PROTECTION, text: "Buy price 26.40 is 2.40 (the greater of 10% and 0.15) or more above the best offer 24.00: limit order price protection allows up to 26.39"}]
            """);
        passes("""
            venue: {start: "10:00:00", priceProtection: {limitProtection: {percent: 10}}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "10.00"}]
            steps:
              - sell: {id: S1, by: MM, qty: 100, price: "10.13"}
              - buy: {id: B1, by: A, qty: 10, price: "11.15"}
              - expect:
                  rejects: [{id: B1, code: PRICE_PROTECTION, text: "Buy price 11.15 is more than 1.013 (10%) above the best offer 10.13: limit order price protection allows up to 11.14"}]
            """);
        ScenarioException collarFlags = assertThrows(ScenarioException.class, () -> ScenarioParser.parse("""
            venue: {priceProtection: {marketCollar: {percent: 5, atThreshold: true}}}
            instruments: [{symbol: XYZ}]
            steps: []
            """, null));
        assertTrue(collarFlags.getMessage().contains("atThreshold"), collarFlags.getMessage());
    }

    @Test
    void regularHoursOrdersHeldInThePreMarketFollowTheOpeningCutoffs() {
        // Cboe BZX: regular-hours market orders until 9:28, and no cancels of orders for the open from 9:28.
        passes("""
            venue: {start: "09:00:00", preMarket: "04:00:00", cutoffs: CBOE}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: LIM, by: A, qty: 100, price: "50.00"}
              - buy: {id: LIM2, by: A, qty: 10, price: "49.00"}
              - buy: {id: EXT, by: A, qty: 10, price: "48.00", extendedHours: true}
              - sell: {id: S1, by: B, qty: 100, price: "50.00"}
              - {at: "09:27:59", cancel: {id: LIM2, by: A}}
              - {at: "09:28:00", buy: {id: MKT, by: A, qty: 10}}
              - cancel: {id: LIM, by: A}
              - amend: {id: LIM, by: A, qty: 90}
              - cancelAll: {by: A, reason: MASS_CANCEL}
              - buy: {id: LIM3, by: A, qty: 10, price: "49.00"}
              - expect:
                  rejects: [{id: MKT, code: TOO_LATE, text: "Regular-hours market orders are not accepted from 09:28:00, 2 minutes before the opening auction at 09:30:00"}]
                  events:
                    - {type: CancelRejected, code: TOO_LATE, text: "Regular-hours orders are not cancelled or replaced from 09:28:00, 2 minutes before the opening auction at 09:30:00"}
                    - {type: CancelRejected, responseTo: REPLACE, code: TOO_LATE}
                  orders: {LIM: {status: NEW, qty: 100, held: true}, LIM2: CANCELLED, EXT: CANCELLED, LIM3: NEW}
              - at: "09:30:00"
              - expect: {phase: CONTINUOUS, auction: {auction: OPENING, volume: 100}, orders: {LIM: FILLED}}
              - cancel: {id: LIM3, by: A}
              - expect: {orders: {LIM3: CANCELLED}}
            """);
    }

    @Test
    void cutoffTextSaysHowLongBeforeTheAuctionExactly() {
        passes("""
            venue:
              start: "15:59:00"
              closingCall: "16:00:00"
              close: "16:00:00"
              cutoffs: {marketOnClose: 1500ms, limitOnClose: 500ms}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: LOC0, by: A, qty: 10, price: "50.00", tif: ATC}
              - {at: "15:59:58.500", buy: {id: MOC, by: A, qty: 10, tif: ATC}}
              - {at: "15:59:59.500", buy: {id: LOC, by: A, qty: 10, price: "50.00", tif: ATC}}
              - expect:
                  rejects:
                    - {id: MOC, code: TOO_LATE, text: "Market-on-close orders are not accepted from 15:59:58.500, 1.5 seconds before the closing auction at 16:00:00"}
                    - {id: LOC, code: TOO_LATE, text: "Limit-on-close orders are not accepted from 15:59:59.500, 500 milliseconds before the closing auction at 16:00:00"}
            """);
        // A cutoff longer than the morning applies from midnight: its length is left out.
        passes("""
            venue: {start: "09:00:00", cutoffs: {marketOnOpen: "20:00:00", limitOnOpen: 90s}}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: MOO, by: A, qty: 10, tif: OPG}
              - {at: "09:28:30", buy: {id: LOO, by: A, qty: 10, price: "50.00", tif: OPG}}
              - expect:
                  rejects:
                    - {id: MOO, code: TOO_LATE, text: "Market-on-open orders are not accepted on the day of the opening auction at 09:30:00"}
                    - {id: LOO, code: TOO_LATE, text: "Limit-on-open orders are not accepted from 09:28:30, 90 seconds before the opening auction at 09:30:00"}
            """);
    }

    @Test
    void auctionOnlyOrdersHaveEntryAndCancelCutoffs() {
        // Nasdaq: MOO/LOO until 9:28, cancels until 9:25; MOC until 3:55, LOC until 3:58, cancels until 3:50.
        passes("""
            venue: {start: "09:20:00", closingCall: "16:00:00", close: "16:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: MOO1, by: A, qty: 100, tif: OPG}
              - buy: {id: LOO1, by: A, qty: 100, price: "50.00", tif: OPG}
              - {at: "09:24:59.999", amend: {id: LOO1, by: A, qty: 90}}
              - {at: "09:25:00", cancel: {id: MOO1, by: A}}
              - amend: {id: LOO1, by: A, qty: 80}
              - {at: "09:28:00", buy: {id: MOO2, by: A, qty: 100, tif: OPG}}
              - buy: {id: LIM, by: A, qty: 10, price: "49.00"}
              - expect:
                  rejects: [{id: MOO2, code: TOO_LATE, text: "Market-on-open orders are not accepted from 09:28:00, 2 minutes before the opening auction at 09:30:00"}]
                  events:
                    - {type: CancelRejected, code: TOO_LATE, text: "At-the-open orders are not cancelled or replaced from 09:25:00, 5 minutes before the opening auction at 09:30:00"}
                    - {type: CancelRejected, responseTo: REPLACE, code: TOO_LATE}
                  orders: {MOO1: NEW, LOO1: {status: NEW, qty: 90}, LIM: NEW}
              - sell: {id: S1, by: B, qty: 190, price: "50.00"}
              - at: "09:30:00"
              - expect: {phase: CONTINUOUS, auction: {auction: OPENING, volume: 190}}
              # Other orders are not affected; at-the-close orders can be cancelled until 15:50.
              - {at: "15:49:00", buy: {id: MOC1, by: A, qty: 100, tif: ATC}}
              - buy: {id: MOC0, by: A, qty: 10, tif: ATC}
              - cancel: {id: MOC0, by: A}
              - {at: "15:50:00", cancel: {id: MOC1, by: A}}
              - cancel: {id: LIM, by: A}
              # The owner's mass cancel leaves them working too.
              - cancelAll: {by: A, reason: MASS_CANCEL}
              - {at: "15:55:00", buy: {id: MOC2, by: A, qty: 100, tif: ATC}}
              - buy: {id: LOC1, by: A, qty: 100, price: "50.00", tif: ATC}
              - {at: "15:58:00", buy: {id: LOC2, by: A, qty: 100, price: "50.00", tif: ATC}}
              - sell: {id: S2, by: B, qty: 200, price: "50.00"}
              - expect:
                  rejects: [{id: MOC2, code: TOO_LATE}, {id: LOC2, code: TOO_LATE}]
                  orders: {MOC0: CANCELLED, MOC1: NEW, LIM: CANCELLED, LOC1: NEW}
              - at: "16:00:00"
              - expect: {phase: CLOSED, auction: {auction: CLOSING, volume: 200}, orders: {MOC1: FILLED, LOC1: FILLED}}
            """);
        // NYSE: every closing cutoff 10 minutes before the close, so 12:50 on a 1:00 p.m. early close day.
        passes("""
            venue:
              start: "09:30:00"
              closingCall: "16:00:00"
              close: "16:00:00"
              date: "2027-12-23"
              earlyCloses: {"2027-12-24": "13:00"}
              cutoffs: {marketOnClose: 10m, limitOnClose: 10m, cancelOnClose: 10m}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - {at: "12:55:00", buy: {id: D1, by: A, qty: 100, tif: ATC}}
              - nextDay: true
              - {at: "12:49:00", buy: {id: D2, by: A, qty: 100, tif: ATC}}
              - {at: "12:50:00", buy: {id: D3, by: A, qty: 100, tif: ATC}}
              - cancel: {id: D2, by: A}
              - expect:
                  rejects: [{id: D3, code: TOO_LATE, text: "Market-on-close orders are not accepted from 12:50:00, 10 minutes before the closing auction at 13:00:00"}]
                  events: [{type: CancelRejected, code: TOO_LATE}]
                  orders: {D2: NEW}
            """);
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse("""
            venue: {cutoffs: LSE}
            instruments: [XYZ]
            steps: []
            """, null));
    }

    @Test
    void heldOrdersAndExtendedHoursEdgesBehaveAsWithoutExtendedHours() {
        // A short sale re-priced by the price test goes back to its own limit when the test ends,
        // even while held off the book for the pre-market session.
        passes("""
            venue: {start: "08:00:00", preMarket: "04:00:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - at: "10:00:00"
              - restrictShortSales: XYZ
              - buy: {id: B1, by: BUYER, qty: 100, price: "50.00", tif: GTC}
              - sell: {id: S1, by: SHORTY, qty: 100, price: "49.00", tif: GTC, short: true}
              - expect: {book: {XYZ: {bids: [["50.00", 100]], asks: [["50.01", 100]]}}}
              - nextDay: true
              - nextDay: true
              - expect: {orders: {S1: {price: "49.00", held: true}}}
              - at: "09:30:00"
              - expect: {phase: CONTINUOUS, trades: [{qty: 100}]}
            """);
        // The pre-market cross after a Level 3 halt sets no static price range reference.
        passes("""
            venue: {start: "08:00:00", preMarket: "04:00:00", postMarket: "20:00:00", circuitBreaker: {index: SPX}}
            instruments:
              - {symbol: SPX, tick: "0.01", reference: "100.00"}
              - {symbol: XYZ, tick: "0.01", reference: "50.00", dynamicRangePercent: 20, staticRangePercent: 5}
            steps:
              - at: "10:00:00"
              - marketWideHalt: 3
              - buy: {id: EB, by: FUND, symbol: XYZ, qty: 100, price: "52.40", tif: GTC, extendedHours: true}
              - sell: {id: ES, by: MM, symbol: XYZ, qty: 100, price: "52.00", tif: GTC, extendedHours: true}
              - at: "16:06:00"
              - expect: {noTrades: true, phase: {XYZ: CLOSED}}
              - nextDay: true
              - expect:
                  phase: {XYZ: PRE_MARKET}
                  auction: {XYZ: {auction: REOPENING, price: "52.00", volume: 100}}
              # 9% above the previous close: outside the 5% static range, whatever the pre-market did.
              - buy: {id: RB, by: FUND2, symbol: XYZ, qty: 100, price: "54.50"}
              - sell: {id: RS, by: MM2, symbol: XYZ, qty: 100, price: "54.50"}
              - at: "09:30:00"
              - expect: {phase: {XYZ: VOLATILITY_INTERRUPTION}, noTrades: true}
            """);
        // Post-market entry: regular GTC stops and stop limits wait for tomorrow; a GTD due today is refused.
        // A held order amended down to its filled quantity is done and no longer held.
        passes("""
            venue: {start: "10:00:00", preMarket: "04:00:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: G, by: FUND, qty: 100, price: "50.00", tif: GTC}
              - sell: {id: S, by: MM, qty: 40, price: "50.00"}
              - at: "16:10:00"
              - buy: {id: SM, by: FUND, qty: 100, stop: "51.00", tif: GTC}
              - buy: {id: SL, by: FUND, qty: 100, stop: "51.00", price: "51.50", tif: GTC}
              - buy: {id: GT, by: FUND, qty: 100, price: "49.00", tif: GTD, expireDay: 1}
              - buy: {id: GT2, by: FUND, qty: 100, price: "49.00", tif: GTD, expireDay: 2}
              - expect:
                  phase: POST_MARKET
                  rejects: [{id: GT, code: TIF_NOT_ALLOWED_IN_PHASE}]
                  orders: {SM: NEW, SL: NEW, GT2: {held: true}, G: {status: PARTIALLY_FILLED, held: true}}
              - amend: {id: G, by: FUND, qty: 40}
              - expect: {orders: {G: {status: FILLED, held: false}}}
            """);
        // Closed before the pre-market session, a held order waits for today's opening auction.
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse("""
            venue: {start: "03:30:00", preMarket: "04:00:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - at: "16:10:00"
              - buy: {id: G, by: FUND, qty: 100, price: "49.00", tif: GTC}
              - nextDay: true
              - expect: {phase: CLOSED, orders: {G: {held: true}}}
            """, null));
        String why = String.join("\n", Explainer.explain(result.venue(), Expectations.findOrder(result.venue(), "G")));
        assertTrue(why.contains("until the opening auction"), why);
    }

    @Test
    void extendedHoursTradesCountInVolumeOnlyAndTheShortSaleTestStillApplies() {
        passes("""
            venue: {start: "08:00:00", preMarket: "04:00:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, reference: "50.00"}]
            steps:
              # A pre-market trade 10% below the previous close does not start the short sale price
              # test (measured in regular hours only), and like a Form T trade it counts in volume only.
              - buy: {id: B1, by: MM, qty: 100, price: "45.00", extendedHours: true}
              - sell: {id: S1, by: FUND, qty: 100, price: "45.00", extendedHours: true}
              - expect: {trades: [{price: "45.00", qty: 100}], stats: {XYZ: {open: null, high: null, low: null, last: null, volume: 100}}}
              - at: "09:30:00"
              - buy: {id: B2, by: MM, qty: 10, price: "46.00"}
              - sell: {id: SS1, by: FUND, qty: 10, price: "46.00", short: true}
              - expect: {trades: [{price: "46.00", qty: 10}]}
              # In regular hours the same fall starts it, through the next day.
              - buy: {id: B3, by: MM, qty: 10, price: "45.00"}
              - sell: {id: S3, by: FUND, qty: 10, price: "45.00"}
              - expect: {events: [{type: ShortSaleRestricted, price: "45.00", previousClose: "50.00"}]}
              # It applies in the post-market session too: a short sale keeps above the best bid.
              - at: "16:05:00"
              - buy: {id: B4, by: MM, qty: 10, price: "44.00", extendedHours: true}
              - sell: {id: SS2, by: FUND, qty: 10, price: "43.00", short: true, extendedHours: true}
              - expect: {noTrades: true, orders: {SS2: {status: NEW, price: "44.01"}}}
              - sell: {id: S4, by: FUND, qty: 10, price: "44.00", extendedHours: true}
              - expect:
                  phase: POST_MARKET
                  trades: [{price: "44.00", qty: 10}]
                  stats: {XYZ: {high: "46.00", low: "45.00", last: "45.00", volume: 130}}
            """);
    }

    @Test
    void extendedHoursSessionsTradeOnlyExtendedHoursOrders() {
        passes("""
            venue: {start: "03:30:00", preMarket: "04:00:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              # Before the pre-market session the market is closed.
              - buy: {id: EARLY, by: FUND, qty: 100, price: "50.00", extendedHours: true}
              - expect: {phase: CLOSED, rejects: [{id: EARLY, code: MARKET_CLOSED}]}
              - at: "04:00:00"
              - expect: {phase: PRE_MARKET}
              # Extended-hours orders trade continuously.
              - buy: {id: EB, by: FUND, qty: 100, price: "50.00", extendedHours: true}
              - sell: {id: ES, by: MM, qty: 50, price: "50.00", extendedHours: true}
              - expect: {trades: [{price: "50.00", qty: 50}]}
              # A regular-hours order waits off the book for the opening auction, even though it crosses.
              - sell: {id: R1, by: MM2, qty: 100, price: "49.90"}
              - buy: {id: MKT, by: FUND2, qty: 10}
              - expect:
                  noTrades: true
                  orders: {R1: {status: NEW, held: true}, MKT: {held: true}, EB: {held: false, extendedHours: true}}
                  book: {XYZ: {bids: [["50.00", 50]], asks: []}}
              # Market orders cannot be extended-hours orders; regular IOCs cannot trade now.
              - buy: {id: XM, by: FUND, qty: 10, extendedHours: true}
              - buy: {id: XI, by: FUND, qty: 10, price: "50.00", tif: IOC}
              - expect:
                  rejects:
                    - {id: XM, code: INVALID_TIME_IN_FORCE}
                    - {id: XI, code: TIF_NOT_ALLOWED_IN_PHASE}
              # At the open the held orders join the opening auction with the resting extended-hours ones.
              - at: "09:30:00"
              - expect:
                  phase: CONTINUOUS
                  events:
                    - {type: PhaseChanged, phase: OPENING_CALL}
                    - {type: AuctionCompleted, auction: OPENING, volume: 60}
                    - {type: PhaseChanged, phase: CONTINUOUS}
                  orders: {R1: {cum: 60, held: false}, MKT: FILLED, EB: FILLED}
                  stats: {XYZ: {volume: 110}}
            """);
        passes("""
            venue: {start: "15:59:00", postMarket: "20:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - buy: {id: DAY, by: FUND, qty: 100, price: "49.00"}
              - buy: {id: EXT, by: FUND, qty: 100, price: "49.50", extendedHours: true}
              - sell: {id: GTC, by: MM, qty: 100, price: "52.00", tif: GTC}
              - buy: {id: C1, by: A, qty: 100, price: "50.00", tif: ATC}
              - sell: {id: C2, by: B, qty: 100, price: "50.00", tif: ATC}
              # After the closing auction the post-market session starts: regular DAY orders expire,
              # extended-hours ones keep trading, and regular GTC orders wait off the book.
              - at: "16:05:00"
              - expect:
                  phase: POST_MARKET
                  trades: [{price: "50.00", qty: 100}]
                  stats: {XYZ: {close: "50.00"}}
                  orders: {DAY: EXPIRED, EXT: NEW, GTC: {status: NEW, held: true}}
                  book: {XYZ: {bids: [["49.50", 100]], asks: []}}
              - sell: {id: PS, by: MM, qty: 40, price: "49.50", extendedHours: true}
              - buy: {id: LATE, by: FUND, qty: 10, price: "49.00"}
              - buy: {id: GTC2, by: FUND, qty: 10, price: "48.00", tif: GTC}
              - expect:
                  trades: [{price: "49.50", qty: 40}]
                  rejects: [{id: LATE, code: TIF_NOT_ALLOWED_IN_PHASE}]
                  orders: {GTC2: {held: true}}
              # At the end of the post-market session extended-hours DAY orders expire.
              - at: "20:00:00"
              - expect:
                  phase: CLOSED
                  orders: {EXT: EXPIRED, GTC: NEW, GTC2: NEW}
              # The next day starts from the closing auction price, not the post-market trade.
              - nextDay: true
              - expect:
                  phase: CONTINUOUS
                  orders: {GTC: {held: false}}
                  book: {XYZ: {bids: [["48.00", 10]], asks: [["52.00", 100]]}}
            """);
    }

    @Test
    void operatorMarketWideHaltsFollowTheSameRules() {
        String head = """
            venue: {start: "10:00:00"}
            instruments:
              - {symbol: AAA, tick: "0.01", reference: "10.00"}
              - {symbol: BBB, tick: "0.01", reference: "20.00"}
            steps:
            """;
        passes(head + """
              - halt: AAA
              - marketWideHalt: 1
              - expect:
                  phase: {AAA: HALTED, BBB: HALTED}
                  events: [{type: MarketWideHalt, level: 1, index: null, price: null, endsAt: "10:15:00"}]
              - at: "10:15:00"
              # A halt by the operator outlasts the market-wide one.
              - expect: {phase: {AAA: HALTED, BBB: CONTINUOUS}}
              - resume: AAA
              - expect: {phase: {AAA: CONTINUOUS}}
            """);
        // A Limit Up-Limit Down pause interrupted by the halt keeps its band as the reference when the
        // re-opening does not trade, as its own reopening would.
        passes("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", luld: 1}]
            steps:
              - sell: {id: S, by: MM, qty: 100, price: "40.00"}
              - at: "10:00:15"
              - expect: {phase: VOLATILITY_INTERRUPTION}
              - {at: "10:01:00", marketWideHalt: 1}
              - expect: {phase: HALTED}
              - at: "10:16:00"
              - expect:
                  phase: CONTINUOUS
                  events: [{type: PriceBand, reference: "47.50", lower: "45.13", upper: "49.88"}]
            """);
        ScenarioRunner.Result again = ScenarioRunner.run(ScenarioParser.parse(head + """
              - marketWideHalt: {level: 2}
              - at: "10:15:00"
              - marketWideHalt: 1
            """, null));
        assertTrue(again.error() != null && again.error().contains("Level 2 was already reached"), String.valueOf(again.error()));
        ScenarioRunner.Result during = ScenarioRunner.run(ScenarioParser.parse(head + """
              - marketWideHalt: 1
              - resume: BBB
            """, null));
        assertTrue(during.error() != null && during.error().contains("market-wide circuit breaker halt"), String.valueOf(during.error()));
        ScenarioRunner.Result late = ScenarioRunner.run(ScenarioParser.parse(head.replace("10:00:00", "15:25:01") + """
              - marketWideHalt: 2
            """, null));
        assertTrue(late.error() != null && late.error().contains("only up to 15:25"), String.valueOf(late.error()));
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(head + "  - marketWideHalt: 4\n", null));
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(
            head.replace("start: \"10:00:00\"", "start: \"10:00:00\", circuitBreaker: {index: NOPE}"), null));
        // The journal writes the step and the index back.
        Scenario original = ScenarioParser.parse(head.replace("start: \"10:00:00\"", "start: \"10:00:00\", circuitBreaker: {index: AAA}")
            + "  - marketWideHalt: 3\n", null);
        String written = ScenarioWriter.write(original.name(), null, original.config(), original.steps());
        assertTrue(written.contains("marketWideHalt: 3") && written.contains("index: \"AAA\""), written);
        assertTrue(ScenarioRunner.run(ScenarioParser.parse(written, null)).passed(), written);
    }

    private static String text(Event event) {
        return Json.write(Json.event(event));
    }
}
