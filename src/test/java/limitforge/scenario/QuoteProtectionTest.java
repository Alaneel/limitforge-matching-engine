package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.QuoteProtection;

import org.junit.jupiter.api.Test;

/** Market maker protection: quotes pulled after too many fills in a window, refused until reset. */
class QuoteProtectionTest {

    private static final String HEAD = """
        venue: {start: "10:00:00"}
        instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}, {symbol: ABC, tick: "0.01", reference: "20.00"}]
        """;

    private static ScenarioRunner.Result run(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(HEAD + yaml, null));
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

    private static List<String> acks(ScenarioRunner.Result result, String quoteId) {
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.QuoteAcknowledged ack && ack.quoteId().equals(quoteId)) {
                return ack.entries().stream().map(r -> r.entryId() + " " + (r.accepted() ? "accepted" : r.code().name())).toList();
            }
        }
        return null;
    }

    // Volume over the limit pulls both sides; later quotes in that instrument are refused until a reset.
    @Test
    void volumeOverTheLimitPullsTheQuotesUntilReset() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 150}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 300, offer: "50.10", offerSize: 300}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.90"}
              - expect:
                  book: {XYZ: {bids: [["49.90", 200]], asks: [["50.10", 300]]}}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 100, price: "50.10"}
              - expect:
                  book: {XYZ: {bids: [], asks: []}}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.80", bidSize: 100}
              - quote: {by: MM, id: Q3, reset: true, entry: E, symbol: XYZ, bid: "49.80", bidSize: 300}
              - expect:
                  book: {XYZ: {bids: [["49.80", 300]]}}
              # The count started again from zero.
              - sell: {id: S2, by: T, symbol: XYZ, qty: 100, price: "49.80"}
              - expect:
                  book: {XYZ: {bids: [["49.80", 200]]}}
            """);
        assertEquals(List.of("MM XYZ volume 200 > 150"), triggers(result));
        assertEquals(List.of("Q1:E:B 200", "Q1:E:S 200"), pulled(result));
        assertEquals(List.of("E QUOTE_PROTECTION"), acks(result, "Q2"));
        assertEquals(List.of("E accepted"), acks(result, "Q3"));
    }

    // The limit is strict: exactly the limit does not trip.
    @Test
    void exactlyTheLimitDoesNotTrip() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 200}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 300, offer: "50.10", offerSize: 300}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.90"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 100, price: "50.10"}
              - expect:
                  book: {XYZ: {bids: [["49.90", 200]], asks: [["50.10", 200]]}}
            """);
        assertEquals(List.of(), triggers(result));
    }

    // Fills older than the window before the latest fill no longer count.
    @Test
    void fillsOutsideTheWindowDoNotCount() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 150}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 300, offer: "50.10", offerSize: 300}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.90"}
              - at: "10:00:01.001"
                buy: {id: B1, by: T, symbol: XYZ, qty: 100, price: "50.10"}
              - expect:
                  book: {XYZ: {bids: [["49.90", 200]], asks: [["50.10", 200]]}}
              - at: "10:00:02.001"
                buy: {id: B2, by: T, symbol: XYZ, qty: 100, price: "50.10"}
            """);
        assertEquals(List.of("MM XYZ volume 200 > 150"), triggers(result));
    }

    // The fill count limit counts fills, not quantity.
    @Test
    void tooManyFillsTrips() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, fills: 2}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 300}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 10, price: "49.90"}
              - sell: {id: S2, by: T, symbol: XYZ, qty: 10, price: "49.90"}
              - expect:
                  book: {XYZ: {bids: [["49.90", 280]]}}
              - sell: {id: S3, by: T, symbol: XYZ, qty: 10, price: "49.90"}
            """);
        assertEquals(List.of("MM XYZ fills 3 > 2"), triggers(result));
        assertEquals(List.of("Q1:E:B 270"), pulled(result));
    }

    // Percentage of quote: each fill as a percentage of the size quoted on its side, added up. A
    // refresh's size is what later fills are measured against.
    @Test
    void percentageOfQuoteAddsUpFillsAgainstTheQuotedSize() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, percent: 100}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.10", offerSize: 200}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 60, price: "49.90"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 60, price: "50.10"}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 10}
              - expect:
                  book: {XYZ: {bids: [["49.90", 10]], asks: [["50.10", 140]]}}
              - sell: {id: S2, by: T, symbol: XYZ, qty: 1, price: "49.90"}
            """);
        // 60% + 30%, then 1 of the refreshed 10 is 10%: 100% exactly does not trip...
        assertEquals(List.of(), triggers(result));
        ScenarioRunner.Result more = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, percent: 100}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.10", offerSize: 200}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 60, price: "49.90"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 60, price: "50.10"}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 10}
              - sell: {id: S2, by: T, symbol: XYZ, qty: 2, price: "49.90"}
            """);
        // ... 2 of 10 (20%) does.
        assertEquals(List.of("MM XYZ percent 110 > 100"), triggers(more));
        // Each fill's percentage is rounded: 2 of 3 is 67%.
        ScenarioRunner.Result rounded = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, percent: 133}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 3, offer: "50.10", offerSize: 3}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 2, price: "49.90"}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 2, price: "50.10"}
            """);
        assertEquals(List.of("MM XYZ percent 134 > 133"), triggers(rounded));
    }

    // A quote that trades on arrival counts too: what is left of it is pulled, its other side is not
    // set, and the entry is rejected.
    @Test
    void aQuoteThatTradesOnArrivalCounts() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 50}}]
            steps:
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.90"}
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.95", bidSize: 200, offer: "50.10", offerSize: 100}
              - expect:
                  book: {XYZ: {bids: [], asks: []}}
            """);
        assertEquals(List.of("MM XYZ volume 100 > 50"), triggers(result));
        assertEquals(List.of("Q1:E:B 100"), pulled(result));
        assertEquals(List.of("E QUOTE_PROTECTION"), acks(result, "Q1"));
    }

    // Protection is per instrument: the other instrument's quotes stay and can be refreshed.
    @Test
    void otherInstrumentsAreNotTouched() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 50}}]
            steps:
              - quote: {by: MM, id: Q1, entries: [{symbol: XYZ, id: X, bid: "49.90", bidSize: 100}, {symbol: ABC, id: A, bid: "19.90", bidSize: 100}]}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 60, price: "49.90"}
              - quote: {by: MM, id: Q2, entries: [{symbol: XYZ, id: X, bid: "49.90", bidSize: 100}, {symbol: ABC, id: A, bid: "19.91", bidSize: 100}]}
              - expect:
                  book: {XYZ: {bids: []}, ABC: {bids: [["19.91", 100]]}}
            """);
        assertEquals(List.of("X QUOTE_PROTECTION", "A accepted"), acks(result, "Q2"));
    }

    // Plain orders do not count, nor do trades against the participant's own orders; a new day clears it all.
    @Test
    void ordersOwnTradesAndANewDayDoNotCount() {
        ScenarioRunner.Result result = run("""
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 50}}]
            steps:
              - buy: {id: O1, by: MM, symbol: XYZ, qty: 100, price: "49.80"}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 100, price: "49.80"}
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, offer: "50.10", offerSize: 100}
              - buy: {id: O2, by: MM, symbol: XYZ, qty: 60, price: "50.10"}
              - expect:
                  book: {XYZ: {asks: [["50.10", 40]]}}
              - buy: {id: B1, by: T, symbol: XYZ, qty: 40, price: "50.10"}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, offer: "50.10", offerSize: 100}
              - buy: {id: B2, by: T, symbol: XYZ, qty: 60, price: "50.10"}
              - quote: {by: MM, id: Q3, entry: E, symbol: XYZ, offer: "50.10", offerSize: 100}
              - nextDay: true
              - quote: {by: MM, id: Q4, entry: E, symbol: XYZ, offer: "50.10", offerSize: 100}
            """);
        assertEquals(List.of("MM XYZ volume 100 > 50"), triggers(result));
        assertEquals(List.of("E QUOTE_PROTECTION"), acks(result, "Q3"));
        assertEquals(List.of("E accepted"), acks(result, "Q4"));
    }

    // Auction fills do not count.
    @Test
    void auctionFillsDoNotCount() {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse("""
            venue: {start: "09:00:00", open: "09:30:00", closingCall: "16:00:00", close: "16:05:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, quoteProtection: {window: 1s, volume: 50}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "50.00", bidSize: 300}
              - sell: {id: S1, by: T, qty: 100, price: "50.00"}
              - at: "09:30:00"
              - expect:
                  auction: {auction: OPENING, volume: 100}
                  book: {bids: [["50.00", 200]]}
            """, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(List.of(), triggers(result));
    }

    // A reset on its own: no entries, still acknowledged; journaled and replayed the same.
    @Test
    void aResetOnItsOwnJournalsAndReplays() {
        String yaml = """
            participants: [{id: MM, quoteProtection: {window: 1500ms, volume: 50, fills: 3, percent: 250}}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100}
              - sell: {id: S1, by: T, symbol: XYZ, qty: 60, price: "49.90"}
              - quote: {by: MM, id: R, reset: true}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100}
            """;
        ScenarioRunner.Result result = run(yaml);
        assertEquals(List.of(), acks(result, "R"));
        assertEquals(List.of("E accepted"), acks(result, "Q2"));
        Scenario scenario = ScenarioParser.parse(HEAD + yaml, null);
        assertEquals(new QuoteProtection(java.time.Duration.ofMillis(1500), 50, 3, 250),
            scenario.config().participants().get(0).quoteProtection());
        String text = ScenarioWriter.write("j", "d", scenario.config(), scenario.steps());
        Scenario back = ScenarioParser.parse(text, null);
        assertEquals(scenario.config().participants(), back.config().participants());
        assertEquals(scenario.steps().get(2).command(), back.steps().get(2).command());
        assertEquals(new Command.Quote("MM", "R", List.of(), true), back.steps().get(2).command());
    }

    @Test
    void badSettingsAreRefused() {
        for (String bad : List.of("{volume: 10}", "{window: 1s}", "{window: 0s, volume: 10}", "{window: 1s, volume: -1}",
            "{window: 1s, fills: 2.5}", "{window: 1s, volume: 10, size: 3}")) {
            assertThrows(ScenarioException.class, () -> ScenarioParser.parse(HEAD
                + "participants: [{id: MM, quoteProtection: " + bad + "}]\nsteps: []\n", null), bad);
        }
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(HEAD
            + "steps:\n  - quote: {by: MM, entries: []}\n", null));
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(HEAD
            + "steps:\n  - quote: {by: MM, reset: yes please}\n", null));
    }
}
