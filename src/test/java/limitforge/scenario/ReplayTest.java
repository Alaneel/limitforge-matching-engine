package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import limitforge.core.Event;
import limitforge.core.Replay;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Recorded market data (LOBSTER message files) played into the venue as background flow. */
class ReplayTest {

    private static final String HEAD = """
        venue: {start: "10:00:00"}
        instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
        """;

    private static ScenarioRunner.Result run(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(HEAD + yaml, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        return result;
    }

    private static Event.ReplayFinished finished(ScenarioRunner.Result result) {
        Event.ReplayFinished found = null;
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.ReplayFinished e) found = e;
        }
        return found;
    }

    // Submissions build the book; a partial cancellation keeps the order's place; a deletion removes it.
    @Test
    void submissionsCancellationsAndDeletionsShapeTheBook() {
        ScenarioRunner.Result result = run("""
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  36000.6,1,102,200,501000,-1
                  36001,1,103,50,499000,1
                  36002,2,101,40,499000,1
                  36003.25,3,102,200,501000,-1
            steps:
              - at: "10:00:01.5"
              - expect:
                  book: {bids: [["49.90", 150]], asks: [["50.10", 200]]}
                  orders: {"REPLAY-MM-XYZ/L103": {ahead: 100}}
              - at: "10:00:02"
              - expect:
                  book: {bids: [["49.90", 110]], asks: [["50.10", 200]]}
                  orders: {"REPLAY-MM-XYZ/L103": {ahead: 60}}
              - at: "10:00:03.25"
              - expect:
                  book: {bids: [["49.90", 110]], asks: []}
                  events: [{type: ReplayFinished, symbol: XYZ, messages: 5, applied: 5, clamped: 0}]
            """);
        assertEquals(Map.of(), finished(result).skipped());
    }

    // An execution trades as an immediate-or-cancel order: the test's order ahead in the queue fills
    // first and the recorded order stays, until its own deletion.
    @Test
    void anExecutionFillsWhatRestsAheadOfTheRecordedOrder() {
        run("""
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  36001,4,101,100,499000,1
                  36002,3,101,100,499000,1
            steps:
              - buy: {id: A1, by: ALGO, qty: 100, price: "49.90"}
              - at: "10:00:01"
              - expect:
                  trades: [{buyer: ALGO, seller: REPLAY-TK-XYZ, qty: 100, price: "49.90"}]
                  orders: {A1: FILLED, "REPLAY-MM-XYZ/L101": {leaves: 100}}
              - at: "10:00:02"
              - expect:
                  book: {bids: []}
            """);
    }

    // An order amended by a cancellation is still the recorded order for the messages after it; a
    // cancellation of nothing changes nothing; an execution larger than what is left is counted.
    @Test
    void anAmendedOrderIsFollowedThroughLaterMessages() {
        ScenarioRunner.Result result = run("""
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  36001,2,101,40,499000,1
                  36001,2,101,0,499000,1
                  36002,2,101,10,499000,1
                  36003,4,101,80,499000,1
            steps:
              - at: "10:00:02"
              - expect:
                  book: {bids: [["49.90", 50]]}
              - at: "10:00:03"
              - expect:
                  trades: [{buyer: REPLAY-MM-XYZ, seller: REPLAY-TK-XYZ, qty: 50, price: "49.90"}]
                  book: {bids: []}
                  events: [{type: ReplayFinished, applied: 5, clamped: 1}]
            """);
        long replaced = result.venue().eventsAfter(0).stream().filter(e -> e instanceof Event.OrderReplaced).count();
        assertEquals(2, replaced);
    }

    // With executions: remove, the recorded order loses the quantity and nothing trades.
    @Test
    void removeTakesTheQuantityOffTheRecordedOrderWithoutATrade() {
        run("""
            replays:
              - symbol: XYZ
                executions: remove
                messages: |
                  36000.5,1,101,100,499000,1
                  36001,4,101,30,499000,1
            steps:
              - buy: {id: A1, by: ALGO, qty: 100, price: "49.90"}
              - at: "10:00:01"
              - expect:
                  noTrades: true
                  book: {bids: [["49.90", 170]]}
                  orders: {A1: NEW}
            """);
    }

    // Messages for orders the replay never entered, or that a test's order took, are skipped and counted.
    @Test
    void missingOrdersAndIgnoredEventsAreCounted() {
        ScenarioRunner.Result result = run("""
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  36000.6,1,103,50,498000,1
                  36002,4,101,100,499000,1
                  36002,2,999,10,499000,1
                  36002,2,103,80,498000,1
                  36002,5,0,10,500000,1
                  36002,6,0,500,500000,1
            steps:
              - at: "10:00:01"
              - sell: {id: S1, by: ALGO, qty: 100, price: "49.90"}
              - at: "10:00:02"
              - expect:
                  book: {bids: []}
                  events: [{type: ReplayFinished, messages: 7, applied: 3, clamped: 1}]
            """);
        assertEquals(Map.of("orderGone", 1L, "unknownOrder", 1L, "hiddenExecution", 1L, "crossTrade", 1L),
            finished(result).skipped());
    }

    // A trading halt marker halts the instrument; trading resumes through a re-opening auction.
    @Test
    void haltMarkersHaltAndResume() {
        run("""
            replays:
              - symbol: XYZ
                messages: |
                  36001,7,0,0,-1,-1
                  36002,1,101,100,499000,1
                  36002,1,102,100,499000,-1
                  36003,7,0,0,0,-1
                  36004,7,0,0,1,-1
            steps:
              - at: "10:00:03"
              - expect:
                  phase: HALTED
                  noTrades: true
              - at: "10:00:04"
              - expect:
                  phase: CONTINUOUS
                  auction: {auction: REOPENING, price: "49.90", volume: 100}
            """);
    }

    // A replay plays on its own day only; messages the venue cannot apply are skipped with the reason.
    @Test
    void aLaterDaysReplayWaitsAndUnappliableMessagesAreSkipped() {
        ScenarioRunner.Result result = run("""
            replays:
              - symbol: XYZ
                day: 2
                messages: |
                  36000.5,1,101,100,499000,1
                  36000.5,1,101,100,499000,1
                  36000.5,1,102,100,499050,1
                  36000.5,7,0,0,1,-1
                  36000.6,7,0,0,-1,-1
                  36000.7,4,101,10,499000,1
                  36000.8,7,0,0,0,-1
            steps:
              - at: "10:00:01"
              - expect:
                  book: {bids: []}
              - nextDay: true
              - at: "10:00:01"
              - expect:
                  phase: HALTED
                  book: {bids: [["49.90", 100]]}
                  noTrades: true
            """);
        assertEquals(Map.of("duplicateOrder", 1L, "priceNotAccepted", 1L, "haltNotApplied", 1L, "notContinuous", 1L,
            "quotingResumes", 1L), finished(result).skipped());
        assertEquals(2, finished(result).applied());
    }

    // Messages left when the replay's day ends are not played on the next day.
    @Test
    void messagesLeftAtTheEndOfTheDayAreSkipped() {
        ScenarioRunner.Result result = run("""
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  72000,1,102,100,499000,1
            steps:
              - at: "10:00:01"
              - nextDay: true
              - at: "20:00:00"
              - expect:
                  book: {bids: []}
            """);
        assertEquals(Map.of("dayEnded", 1L), finished(result).skipped());
        assertEquals(1, finished(result).applied());
    }

    // A file is read relative to the scenario, with an offset; journals name the file and replay the same.
    @Test
    void aFileRelativeToTheScenarioIsReadAndJournaled(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("XYZ_message.csv"), "35000.5,1,101,100,499000,1\n35001,3,101,100,499000,1\n");
        Path scenario = dir.resolve("s.yaml");
        Files.writeString(scenario, HEAD + """
            replays:
              - {symbol: XYZ, file: XYZ_message.csv, offset: 1000s, maker: HIST, taker: HIST-TK}
            steps:
              - at: "10:00:00.5"
              - expect:
                  orders: {"HIST/L101": NEW}
            """);
        Scenario parsed = ScenarioParser.parse(scenario);
        Replay replay = parsed.config().replays().get(0);
        assertEquals(java.time.LocalTime.of(10, 0, 0, 500_000_000), replay.messages().get(0).time());
        ScenarioRunner.Result result = ScenarioRunner.run(parsed);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        Scenario back = ScenarioParser.parse(ScenarioWriter.write("j", "d", parsed.config(), parsed.steps()), null);
        assertEquals(parsed.config().replays(), back.config().replays());
        assertEquals(dir.resolve("XYZ_message.csv").toAbsolutePath().normalize().toString(), back.config().replays().get(0).source());
    }

    // Inline messages are journaled inline, with any offset applied, and replay to the same events.
    @Test
    void inlineMessagesRoundTrip() {
        Scenario parsed = ScenarioParser.parse(HEAD + """
            replays:
              - symbol: XYZ
                offset: 2s
                day: 1
                executions: remove
                messages: |
                  35999.000000001,1,101,100,499000,1
                  36000.25,7,0,0,-1,-1
            steps: []
            """, null);
        Scenario back = ScenarioParser.parse(ScenarioWriter.write("j", "d", parsed.config(), parsed.steps()), null);
        assertEquals(parsed.config().replays().get(0).messages(), back.config().replays().get(0).messages());
        assertEquals(java.time.LocalTime.of(10, 0, 1, 1), back.config().replays().get(0).messages().get(0).time());
        assertEquals(Replay.Executions.REMOVE, back.config().replays().get(0).executions());
    }

    @Test
    void badReplaysAreRefused() {
        for (String bad : List.of(
            "- {symbol: XYZ, messages: \"36000,1,1,10,499000\"}",
            "- {symbol: XYZ, messages: \"36001,1,1,10,499000,1\\n36000,1,2,10,499000,1\"}",
            "- {symbol: XYZ, messages: \"36000,8,1,10,499000,1\"}",
            "- {symbol: XYZ, messages: \"36000,1,1,10,499000,2\"}",
            "- {symbol: XYZ, messages: \"36000.0000000001,1,1,10,499000,1\"}",
            "- {symbol: XYZ, messages: \"86399,1,1,10,499000,1\", offset: 2s}",
            "- {symbol: NOPE, messages: \"36000,1,1,10,499000,1\"}",
            "- {symbol: XYZ}",
            "- {symbol: XYZ, messages: \"\", file: x.csv}",
            "- {symbol: XYZ, messages: \"\", executions: sometimes}",
            "- {symbol: XYZ, messages: \"\", maker: SAME, taker: SAME}")) {
            assertThrows(ScenarioException.class, () -> ScenarioParser.parse(HEAD + "replays:\n  " + bad + "\nsteps: []\n", null), bad);
        }
    }
}
