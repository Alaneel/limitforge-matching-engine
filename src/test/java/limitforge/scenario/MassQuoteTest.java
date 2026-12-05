package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.QuoteEntry;

import org.junit.jupiter.api.Test;

/** Mass quote edge cases: sizes after fills and busts, cutoffs, own-quote withdrawal, journaling. */
class MassQuoteTest {

    private static ScenarioRunner.Result run(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        return result;
    }

    private static List<String> acks(ScenarioRunner.Result result, String quoteId) {
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.QuoteAcknowledged ack && ack.quoteId().equals(quoteId)) {
                return ack.entries().stream().map(r -> r.entryId() + " " + (r.accepted() ? "accepted" : r.code() + " " + r.text())).toList();
            }
        }
        return null;
    }

    // Quantity limits apply to a refresh's new open size, not to everything the quote traded today.
    @Test
    void refreshAfterFillsIsCheckedOnCumulativeQuantity() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, maxOrderQty: 1000}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 600}
              - sell: {id: S1, by: T, qty: 500, price: "49.90"}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 600}
            """);
        assertEquals(List.of("E accepted"), acks(result, "Q2"));
    }

    // After a bust of a quote fill, a refresh still gets the size asked for.
    @Test
    void refreshAfterBustGetsTheSizeAskedFor() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 200}
              - sell: {id: S1, by: T, qty: 100, price: "49.90"}
              - bust: 1
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 200}
              - expect:
                  orders: {"MM/Q2:E:B": {leaves: 200}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    // ... even a size at or below the busted quantity, which must not end the quote.
    @Test
    void refreshAfterBustNotEndedSilently() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 200}
              - sell: {id: S1, by: T, qty: 100, price: "49.90"}
              - bust: 1
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 50}
              - expect:
                  book: {XYZ: {bids: [["49.90", 50]]}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    // A reused QuoteID is rejected as a duplicate in the second instrument without touching the first one's quote.
    @Test
    void reusedQuoteIdInAnotherInstrumentDoesNotWithdrawTheFirstInstrumentsQuote() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}, {symbol: ABC, tick: "0.01", reference: "20.00"}]
            steps:
              - quote: {by: MM, id: Q1, entries: [{symbol: XYZ, id: E, bid: "49.90", bidSize: 100}]}
              - quote: {by: MM, id: Q1, entries: [{symbol: ABC, id: E, bid: "19.90", bidSize: 100}]}
              - expect:
                  book: {XYZ: {bids: [["49.90", 100]]}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    // Past the cancel cutoff neither a rejected entry nor QuoteCancel withdraws a quote.
    @Test
    void rejectedEntryDoesNotBypassCancelCutoff() {
        ScenarioRunner.Result result = run("""
            venue: {start: "09:00:00", preMarket: "04:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100}
              - at: "09:29:00"
              - cancel: {id: "Q1:E:B", by: MM}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "49.90", bidSize: 0}
              - expect:
                  orders: {"MM/Q1:E:B": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    @Test
    void quoteCancelDoesNotBypassCancelCutoff() {
        ScenarioRunner.Result result = run("""
            venue: {start: "09:00:00", preMarket: "04:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100}
              - buy: {id: B1, by: MM, qty: 100, price: "49.80"}
              - at: "09:29:00"
              - cancelAll: {by: MM, reason: MASS_CANCEL}
              - expect:
                  orders: {B1: NEW}
              - cancelQuotes: MM
              - expect:
                  orders: {"MM/Q1:E:B": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    // Moving both sides up moves the offer first: no self-trade withdrawal of the old offer.
    @Test
    void movingBothSidesUpIsNotASelfTradeWithdrawal() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.00", offerSize: 100}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "50.05", bidSize: 100, offer: "50.15", offerSize: 100}
            """);
        long selfTrade = result.venue().eventsAfter(0).stream()
            .filter(e -> e instanceof Event.OrderCancelled c && c.reason() == CancelReason.SELF_TRADE).count();
        assertEquals(0, selfTrade);
    }

    // A bid the venue refuses (off the tick) does not withdraw the offer, which the entry did not name.
    @Test
    void rejectedSideDoesNotWithdrawTheUnnamedSide() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.00", offerSize: 100}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "50.005", bidSize: 100}
              - expect:
                  orders: {"MM/Q1:E:S": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }

    // An entry without a symbol (a FIX entry without Symbol) is journaled and replays as rejected.
    @Test
    void journalRoundTripOfEntryWithoutSymbol() {
        limitforge.core.VenueConfig config = ScenarioParser.parse("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps: []
            """, null).config();
        Command.Quote quote = new Command.Quote("MM", "Q1",
            List.of(new QuoteEntry(null, "E", new java.math.BigDecimal("49.90"), 100L, null, null)));
        String text = ScenarioWriter.write("j", "d", config, List.of(new Step(1, java.time.LocalTime.of(10, 0), quote)));
        Scenario back = ScenarioParser.parse(text, null);
        Command.Quote parsed = (Command.Quote) back.steps().get(0).command();
        assertEquals(quote, parsed);
    }

    @Test
    void cancelQuotesWithASymbolNotInAList() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}, {symbol: ABC, tick: "0.01", reference: "20.00"}]
            steps:
              - quote: {by: MM, id: Q1, entries: [{symbol: XYZ, id: X, bid: "49.90", bidSize: 100}, {symbol: ABC, id: A, bid: "19.90", bidSize: 100}]}
              - cancelQuotes: {by: MM, symbols: XYZ}
              - expect:
                  book: {ABC: {bids: [["19.90", 100]]}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
    }
}
