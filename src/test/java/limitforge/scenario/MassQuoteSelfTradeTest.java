package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import limitforge.core.CancelReason;
import limitforge.core.Event;

import org.junit.jupiter.api.Test;

/** Mass quotes meeting the participant's own quotes, and rejected entries near the cancel cutoff. */
class MassQuoteSelfTradeTest {

    private static ScenarioRunner.Result run(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        return result;
    }

    private static List<String> events(ScenarioRunner.Result result) {
        return result.venue().eventsAfter(0).stream().map(Object::toString).toList();
    }

    private static long selfTradeCancels(ScenarioRunner.Result result) {
        return result.venue().eventsAfter(0).stream()
            .filter(e -> e instanceof Event.OrderCancelled c && c.reason() == CancelReason.SELF_TRADE).count();
    }

    private static long ownTrades(ScenarioRunner.Result result, String who) {
        return result.venue().eventsAfter(0).stream()
            .filter(e -> e instanceof Event.Trade t && t.buyer().equals(who) && t.seller().equals(who)).count();
    }

    // Pre-market quote sides are held for the open: a bid raised through the participant's own held
    // offer still withdraws it, or the two would trade with each other in the opening auction.
    @Test
    void heldQuotesCrossingEachOtherTradeWithEachOtherAtTheOpen() {
        ScenarioRunner.Result result = run("""
            venue: {start: "08:00:00", preMarket: "04:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.00", offerSize: 100}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "50.05", bidSize: 100}
              - at: "10:00:00"
            """);
        assertEquals(0, ownTrades(result, "MM"), String.join("\n", events(result)));
    }

    // A bid that crosses the own offer but is refused (here for its size) leaves the offer alone.
    @Test
    void bidOverMaxOrderQtyDoesNotWithdrawTheUnnamedOffer() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            participants: [{id: MM, maxOrderQty: 1000}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.00", offerSize: 100}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "50.00", bidSize: 2000}
              - expect:
                  orders: {"MM/Q1:E:S": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures() + "\n" + String.join("\n", events(result)));
    }

    // Past the opening cancel cutoff, a rejected entry still withdraws the side it has just placed.
    @Test
    void rejectedEntryPastCutoffDoesNotLeaveTheSideItJustPlaced() {
        ScenarioRunner.Result result = run("""
            venue: {start: "09:00:00", preMarket: "04:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - at: "09:29:00"
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.005", offerSize: 100}
              - expect:
                  orders: {"MM/Q1:E:B": CANCELLED}
            """);
        assertTrue(result.failures().isEmpty(), result.failures() + "\n" + String.join("\n", events(result)));
    }

    // cancelQuotes keeps quotes past their cutoff for the same reasons cancelAll keeps orders.
    @Test
    void cancelQuotesWithKillSwitchReasonRespectsCutoffLikeCancelAll() {
        ScenarioRunner.Result result = run("""
            venue: {start: "09:00:00", preMarket: "04:00:00", cutoffs: NASDAQ}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100}
              - buy: {id: B1, by: MM, qty: 100, price: "49.80"}
              - at: "09:29:00"
              - cancelAll: {by: MM, reason: KILL_SWITCH}
              - cancelQuotes: {by: MM, reason: KILL_SWITCH}
              - expect:
                  orders: {B1: NEW, "MM/Q1:E:B": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures() + "\n" + String.join("\n", events(result)));
    }

    @Test
    void bidNotAWholeLotDoesNotWithdrawTheUnnamedOffer() {
        ScenarioRunner.Result result = run("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", lot: 100, reference: "50.00"}]
            steps:
              - quote: {by: MM, id: Q1, entry: E, symbol: XYZ, bid: "49.90", bidSize: 100, offer: "50.00", offerSize: 100}
              - quote: {by: MM, id: Q2, entry: E, symbol: XYZ, bid: "50.00", bidSize: 150}
              - expect:
                  orders: {"MM/Q1:E:S": NEW}
            """);
        assertTrue(result.failures().isEmpty(), result.failures() + "\n" + String.join("\n", events(result)));
    }
}
