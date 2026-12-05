package limitforge.scenario;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import limitforge.core.Event;
import limitforge.core.Replay;
import limitforge.core.VenueConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Review of market data replay: each test demonstrates a suspected bug (they fail on a13c6d3). */
class ReplayReviewTest {

    private static final String HEAD = """
        venue: {start: "10:00:00"}
        instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00"}]
        """;

    private static ScenarioRunner.Result runRaw(String yaml) {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(yaml, null));
        assertTrue(result.error() == null, String.valueOf(result.error()));
        return result;
    }

    private static Event.ReplayFinished finished(ScenarioRunner.Result result) {
        Event.ReplayFinished found = null;
        for (Event event : result.venue().eventsAfter(0)) {
            if (event instanceof Event.ReplayFinished e) found = e;
        }
        return found;
    }

    // 1. A message earlier than the venue's current time is applied with its own (earlier) time:
    // the virtual clock goes backwards and events are stamped before events already emitted.
    @Test
    void messagesBeforeTheStartTimeDoNotMoveTheClockBackwards() {
        ScenarioRunner.Result result = runRaw(HEAD + """
            replays:
              - symbol: XYZ
                messages: |
                  35000,1,101,100,499000,1
            steps:
              - at: "10:00:01"
            """);
        LocalTime last = LocalTime.MIN;
        for (Event event : result.venue().eventsAfter(0)) {
            assertFalse(event.time().isBefore(last), "event " + event + " is earlier than the one before (" + last + ")");
            last = event.time();
        }
    }

    // 2. nextDay marks the replay's remaining messages dayEnded before closeDay() runs the rest of
    // the day, so messages due before the close (here 12:00, close 16:05) are never played,
    // while background flow and the schedule do run through the close.
    @Test
    void nextDayPlaysMessagesDueBeforeTheClose() {
        ScenarioRunner.Result result = runRaw(HEAD + """
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  43200,1,102,100,498000,1
            steps:
              - at: "10:00:01"
              - nextDay: true
            """);
        Event.ReplayFinished done = finished(result);
        assertNotNull(done);
        assertEquals(Map.of(), done.skipped(), "a 12:00 message is due before the 16:05 close, not after the day ended");
        assertEquals(2, done.applied());
    }

    // 3. "A cancellation or execution larger than what is left of the recorded order takes what is
    // left": with executions: trade the IOC is sent for the full recorded size, so it trades past
    // the recorded order into orders queued behind it (here another recorded order).
    @Test
    void anExecutionLargerThanWhatIsLeftDoesNotTradePastTheRecordedOrder() {
        ScenarioRunner.Result result = runRaw(HEAD + """
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499000,1
                  36000.6,1,102,100,499000,1
                  36002,4,101,100,499000,1
            steps:
              - at: "10:00:01"
              - sell: {id: S1, by: ALGO, qty: 60, price: "49.90"}
              - at: "10:00:02"
              - expect:
                  orders: {"REPLAY-MM-XYZ/L102": {leaves: 100}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(1, finished(result).clamped());
    }

    // 4a. A cancellation the venue rejects (the reduced quantity is not a multiple of the lot size)
    // is counted as applied; the book is unchanged and nothing says the message was not applied.
    @Test
    void aRejectedCancellationIsNotCountedAsApplied() {
        ScenarioRunner.Result result = runRaw("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", lot: 100, reference: "50.00"}]
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,300,499000,1
                  36001,2,101,50,499000,1
            steps:
              - at: "10:00:02"
              - expect:
                  book: {bids: [["49.90", 300]]}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        long replaceRejects = result.venue().eventsAfter(0).stream().filter(e -> e instanceof Event.CancelRejected).count();
        assertEquals(1, replaceRejects);
        Event.ReplayFinished done = finished(result);
        assertEquals(1, done.applied(), "the cancellation was refused by the venue, yet counted applied; skipped=" + done.skipped());
    }

    // 4b. Same root cause: an execution IOC the venue rejects (odd size for a lot of 100) is counted applied.
    @Test
    void aRejectedExecutionIsNotCountedAsApplied() {
        ScenarioRunner.Result result = runRaw("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", lot: 100, reference: "50.00"}]
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,300,499000,1
                  36001,4,101,50,499000,1
            steps:
              - at: "10:00:02"
              - expect:
                  noTrades: true
                  book: {bids: [["49.90", 300]]}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        assertEquals(1, finished(result).applied(), "skipped=" + finished(result).skipped());
    }

    // 4c. A partial cancellation of a recorded order that the price collar has since moved away from
    // is refused (the replace restates the order's price, which is re-checked against the collar)
    // and still counted applied; the recorded order keeps its full size.
    @Test
    void aPartialCancellationOfAnOrderOutsideTheMovedCollarStillShrinksIt() {
        ScenarioRunner.Result result = runRaw("""
            venue: {start: "10:00:00"}
            instruments: [{symbol: XYZ, tick: "0.01", reference: "50.00", collarPercent: "10"}]
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,455000,1
                  36000.6,1,102,100,510000,-1
                  36002,2,101,40,455000,1
            steps:
              - at: "10:00:01"
              - buy: {id: B1, by: ALGO, qty: 100, price: "51.00"}
              - at: "10:00:02"
              - expect:
                  orders: {"REPLAY-MM-XYZ/L101": {leaves: 60}}
            """);
        assertTrue(result.failures().isEmpty(), result.failures().toString() + " " + finished(result));
    }

    // 5. messages given as a YAML list (not a block string) is silently read as an empty replay:
    // no error, nothing played, and no ReplayFinished event at all.
    @Test
    void messagesThatAreNotTextAreRefused() {
        assertThrows(ScenarioException.class, () -> ScenarioParser.parse(HEAD + """
            replays:
              - symbol: XYZ
                messages:
                  - "36000.5,1,101,100,499000,1"
            steps: []
            """, null));
    }

    // 6. ScenarioWriter writes a file replay's offset in whole milliseconds; a Replay built through
    // the Java API (VenueConfig.builder().replay) with a finer offset journals to different times.
    @Test
    void aSubMillisecondOffsetIsRefusedRatherThanLostInTheJournal(@TempDir Path dir) throws Exception {
        // Journals write durations in milliseconds, so an offset that is not whole milliseconds would not survive.
        String text = "36000.5,1,101,100,499000,1\n";
        Duration offset = Duration.ofNanos(1_500_000);
        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> new Replay("XYZ", null, null, 1, null, dir.resolve("x.csv").toString(), offset, Replay.lobster(text, offset)));
        assertTrue(refused.getMessage().contains("whole milliseconds"), refused.getMessage());
    }

    // A replay with no messages would never report; a later message for an order whose submission was
    // skipped says so instead of claiming the order rested before the file.
    @Test
    void emptyReplaysAreRefusedAndSkippedSubmissionsAreNamed(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("empty.csv"), "\n");
        Files.writeString(dir.resolve("s.yaml"), HEAD + "replays: [{symbol: XYZ, file: empty.csv}]\nsteps: []\n");
        org.junit.jupiter.api.Assertions.assertThrows(ScenarioException.class, () -> ScenarioParser.parse(dir.resolve("s.yaml")));
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(HEAD + """
            replays:
              - symbol: XYZ
                messages: |
                  36000.5,1,101,100,499050,1
                  36001,3,101,100,499050,1
            steps:
              - at: "10:00:02"
            """, null));
        Event.ReplayFinished done = (Event.ReplayFinished) result.venue().eventsAfter(0).stream()
            .filter(e -> e instanceof Event.ReplayFinished).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("priceNotAccepted", 1L, "notEntered", 1L), done.skipped());
    }

    // A replay maker held to a message rate: a deletion the venue throttles is not counted as applied,
    // and a submission refused once and sent again is a duplicate, not a new order.
    @Test
    void aThrottledDeletionAndAResubmittedRefusedOrderAreSkipped() {
        ScenarioRunner.Result result = ScenarioRunner.run(ScenarioParser.parse(HEAD + """
            participants:
              - {id: REPLAY-MM-XYZ, maxMessagesPerSecond: 1}
            replays:
              - symbol: XYZ
                messages: |
                  36000.1,1,101,100,499000,1
                  36000.2,3,101,100,499000,1
                  36000.3,1,102,100,499000,1
                  36001.5,1,102,100,499000,1
                  36003,1,103,100,499000,1
                  36003.1,2,103,100,499000,1
            steps:
              - at: "10:00:04"
              - expect:
                  book: {bids: [["49.90", 200]]}
            """, null));
        assertTrue(result.failures().isEmpty(), result.failures().toString());
        Event.ReplayFinished done = (Event.ReplayFinished) result.venue().eventsAfter(0).stream()
            .filter(e -> e instanceof Event.ReplayFinished).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("rejected", 3L, "duplicateOrder", 1L), done.skipped());
        assertEquals(2, done.applied());
    }
}
