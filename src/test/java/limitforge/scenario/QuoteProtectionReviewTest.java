package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import limitforge.core.CancelReason;
import limitforge.core.Event;

import org.junit.jupiter.api.Test;

/** Review of market maker protection (commit cf0a2b7): reproductions of suspected bugs. */
class QuoteProtectionReviewTest {

    private static ScenarioRunner.Result run(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        return result;
    }

    private static List<String> triggers(ScenarioRunner.Result result) {
        List<String> out = new ArrayList<>();
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.QuoteProtectionTriggered e) out.add(e.participant() + " " + e.symbol() + " " + e.limit());
        }
        return out;
    }

    private static List<String> pulled(ScenarioRunner.Result result) {
        List<String> out = new ArrayList<>();
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.OrderCancelled c && c.reason() == CancelReason.QUOTE_PROTECTION) {
                out.add(c.clOrdId() + " " + c.cancelledQty());
            }
        }
        return out;
    }

    // Fills shortly after midnight: the window reaches back before 00:00, LocalTime.minus wraps to the
    // evening, and every fill (the latest included) is dropped as "too old", so the protection never trips.
    @Test
    void aWindowReachingBackPastMidnightStillCounts() {
        ScenarioRunner.Result result = run("""
            venue: {start: "00:00:00", open: "00:00:01"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, quoteProtection: {window: 5s, volume: 150}}]
            steps:
              - at: "00:00:02"
                quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 300, offer: "50.10", offerSize: 300}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.90"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 100, price: "50.10"}
            """);
        assertEquals(List.of("MM XYZ volume 200 > 150"), triggers(result));
    }

    // RULES.md: "Once the incoming order has finished matching, the venue ... withdraws the
    // participant's quotes". A stop triggered by a trade is an incoming order of its own (Venue#enter),
    // yet the check only runs at the end of the whole command, so a later stop in the same cascade
    // still trades against quotes that should already have been pulled.
    @Test
    void aStopTriggeredAfterTheTripDoesNotTradeWithThePulledQuote() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, quoteProtection: {window: 1s, fills: 1}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, offer: "50.10", offerSize: 300}
              - buy: {id: ST1, by: S, symbol: XYZ, qty: 10, stop: "50.10"}
              - buy: {id: ST2, by: S, symbol: XYZ, qty: 10, stop: "50.10"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 10, price: "50.10"}
            """);
        // B1 fills (1), ST1 fills (2 > 1: trips once ST1 has finished matching), ST2 finds no quote.
        assertEquals(List.of("MM XYZ fills 2 > 1"), triggers(result));
        assertEquals(List.of("Q1:E:S 280"), pulled(result));
    }

    // SCENARIOS.md: enum values (codes, reasons, ...) ignore case and accept spaces for underscores,
    // and objects inside lists match by the fields written. Inside a list the code is compared with
    // the enum flag of the enclosing field ("entries"), so a loosely written code never matches.
    @Test
    void enumValuesInsideListedObjectsMayBeWrittenLoosely() {
        // Written exactly, it matches...
        run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "50.10", bidSize: 10, offer: "50.00", offerSize: 10}
              - expect:
                  events:
                    - type: QuoteAcknowledged
                      entries: [{entryId: E, code: CROSSED_QUOTE}]
            """);
        // ... and as the docs allow for any enum value, loosely too.
        run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "50.10", bidSize: 10, offer: "50.00", offerSize: 10}
              - expect:
                  events:
                    - type: QuoteAcknowledged
                      entries: [{entryId: E, code: crossed quote}]
            """);
    }

    // QuoteProtection.volume is a long (quantities go up to 10^12), but the parser only takes values
    // that fit an int, so a larger limit is refused, and a journal written for such a venue does not
    // parse back.
    @Test
    void aVolumeLimitAboveTheIntRangeIsAcceptedAndRoundTrips() {
        String yaml = """
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 3000000000}}]
            steps: []
            """;
        Scenario scenario = ScenarioParser.parse(yaml, null);
        assertEquals(3_000_000_000L, scenario.config().participants().get(0).quoteProtection().volume());
        Scenario back = ScenarioParser.parse(ScenarioWriter.write("j", "d", scenario.config(), scenario.steps()), null);
        assertEquals(scenario.config().participants(), back.config().participants());
    }
}
