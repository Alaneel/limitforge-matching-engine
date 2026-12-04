package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import limitforge.core.Event;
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
    }

    @Test
    void writtenScenariosReadBackToTheSameEvents() {
        Scenario original = ScenarioParser.parse(Path.of("examples/amend-and-priority.yaml"));
        String written = ScenarioWriter.write(original.name(), original.description(), original.config(), original.steps());
        Scenario reread = ScenarioParser.parse(written, null);
        List<String> before = ScenarioRunner.run(original).venue().events().stream().map(ScenarioTest::text).toList();
        List<String> after = ScenarioRunner.run(reread).venue().events().stream().map(ScenarioTest::text).toList();
        assertEquals(before, after);
        assertTrue(ScenarioRunner.run(reread).passed(), "expectations survive the round trip");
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

    private static String text(Event event) {
        return Json.write(Json.event(event));
    }
}
