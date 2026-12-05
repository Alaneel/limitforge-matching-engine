package limitforge.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import limitforge.core.Event;
import limitforge.scenario.Json;
import limitforge.scenario.Scenario;
import limitforge.scenario.ScenarioParser;
import limitforge.scenario.ScenarioRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import quickfix.Application;
import quickfix.DefaultMessageFactory;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.SLF4JLogFactory;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.SocketInitiator;
import quickfix.field.MsgType;

/** Drives a served venue the way a trading system under test would: FIX order entry plus HTTP control. */
public class GatewayEndToEndTest {
    private LiveVenue live;
    private final List<FixClient> clients = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    /** A Tuesday, so the next two trading days are the next two dates. */
    private static final java.time.LocalDate DAY_ONE = java.time.LocalDate.of(2027, 1, 5);

    @BeforeEach
    void start() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .instrument(limitforge.core.Instrument.of("VOLA", "0.01", 1).withReferencePrice("100.00")
                .withPriceRanges("1", "5", java.time.Duration.ofSeconds(30)))
            .participant(limitforge.core.Participant.of("BURSTY").withMaxMessagesPerSecond(2))
            .startTime(java.time.LocalTime.of(8, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        options.addDropCopy("RISK");
        options.addDropCopy("DESK=TRADER1");
        live = LiveVenue.start(options);
        JsonNode opened = post("/clock", "{\"to\": \"09:31:00\"}");
        assertTrue(opened.get("ok").asBoolean(), opened.toString());
    }

    @AfterEach
    void stop() {
        clients.forEach(FixClient::close);
        live.close();
    }

    @Test
    void orderLifecycleOverFix() throws Exception {
        FixClient seller = connect("SELLER");
        FixClient buyer = connect("BUYER");

        seller.send(newOrder("S1", '2', 100, "100.00"));
        Message ack = seller.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', ack.getChar(150));
        assertEquals('0', ack.getChar(39));
        assertEquals("100", ack.getString(151));

        buyer.send(newOrder("B1", '1', 60, "100.05"));
        Message buyAck = buyer.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', buyAck.getChar(150));
        Message buyFill = buyer.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', buyFill.getChar(150));
        assertEquals('2', buyFill.getChar(39), "60 of 60 filled");
        assertEquals("100.00", buyFill.getString(31), "trades at the resting price");
        assertEquals("60", buyFill.getString(32));
        assertEquals('2', buyFill.getChar(851), "buyer removed liquidity");

        Message sellFill = seller.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', sellFill.getChar(150));
        assertEquals('1', sellFill.getChar(39));
        assertEquals("40", sellFill.getString(151));
        assertEquals('1', sellFill.getChar(851), "seller added liquidity");
        assertEquals(buyFill.getString(527), sellFill.getString(527), "both sides carry the same trade id");

        // Replace down to 50: 60 already filled, so the order is done (FIX 4.4 C.3.b).
        quickfix.fix44.OrderCancelReplaceRequest replace = new quickfix.fix44.OrderCancelReplaceRequest();
        replace.setString(41, "S1");
        replace.setString(11, "S1-r");
        replace.setString(55, "DEMO");
        replace.setChar(54, '2');
        replace.setChar(40, '2');
        replace.setString(38, "50");
        replace.setString(44, "100.00");
        replace.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        seller.send(replace);
        Message replaced = seller.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150));
        assertEquals("S1", replaced.getString(41));
        assertEquals("S1-r", replaced.getString(11));
        assertEquals("0", replaced.getString(151));
        assertEquals('2', replaced.getChar(39));

        // Cancelling a done order is rejected with OrderCancelReject.
        seller.send(cancel("S1-r", "S1-c"));
        Message reject = seller.next(MsgType.ORDER_CANCEL_REJECT);
        assertEquals("S1-c", reject.getString(11));
        assertEquals('1', reject.getChar(434));
        assertEquals(0, reject.getInt(102), "too late to cancel");

        seller.send(cancel("NOPE", "X-c"));
        assertEquals(1, seller.next(MsgType.ORDER_CANCEL_REJECT).getInt(102), "unknown order");

        // A resting order is cancelled when its owner's FIX session goes away.
        buyer.send(newOrder("B2", '1', 10, "99.00"));
        assertEquals('0', buyer.next(MsgType.EXECUTION_REPORT).getChar(150));
        buyer.close();
        JsonNode order = awaitOrder("BUYER", "B2", "CANCELLED");
        assertTrue(order.get("explanation").toString().contains("session disconnected"), order.toString());
    }

    @Test
    void faultsAndInvalidMessages() throws Exception {
        FixClient client = connect("ALGO");
        JsonNode fault = post("/faults", "{\"by\": \"ALGO\", \"rejectNext\": 1, \"text\": \"venue busy\"}");
        assertTrue(fault.get("ok").asBoolean(), fault.toString());

        client.send(newOrder("A1", '1', 10, "100.00"));
        Message rejected = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', rejected.getChar(150));
        assertTrue(rejected.getString(58).contains("venue busy"));

        client.send(newOrder("A2", '1', 10, "100.003"));
        Message offTick = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', offTick.getChar(150));
        assertTrue(offTick.getString(58).startsWith("INVALID_TICK"), offTick.getString(58));

        Message fractional = newOrder("A3", '1', 10, "100.00");
        fractional.setString(38, "1.5");
        client.send(fractional);
        Message gatewayReject = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', gatewayReject.getChar(150));
        assertEquals("A3", gatewayReject.getString(11));

        post("/faults", "{\"by\": \"ALGO\", \"ackDelayMs\": 300}");
        long sent = System.nanoTime();
        client.send(newOrder("A4", '1', 10, "100.00"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        assertTrue(System.nanoTime() - sent >= TimeUnit.MILLISECONDS.toNanos(300), "ack was delayed");
    }

    @Test
    void httpStepsExpectationsAndJournalReplay() throws Exception {
        FixClient maker = connect("MAKER");
        maker.send(newOrder("M1", '2', 100, "100.10"));
        assertEquals('0', maker.next(MsgType.EXECUTION_REPORT).getChar(150));

        JsonNode result = post("/steps", """
            [
              {"buy": {"id": "T1", "by": "TAKER", "symbol": "DEMO", "qty": 30, "price": "100.10", "tif": "IOC"}},
              {"expect": {"trades": [{"qty": 30, "price": "100.10", "buyer": "TAKER", "seller": "MAKER"}],
                          "orders": {"MAKER/M1": {"leaves": 70}}}}
            ]""");
        assertTrue(result.get("ok").asBoolean(), result.toString());

        JsonNode failing = post("/steps", "{\"expect\": {\"orders\": {\"MAKER/M1\": {\"leaves\": 999}}}}");
        assertFalse(failing.get("ok").asBoolean());
        assertEquals("orders.MAKER/M1.leaves", failing.get("failures").get(0).get("path").asText());

        JsonNode broken = post("/steps", "{\"buy\": {\"id\": \"X\"}}");
        assertFalse(broken.get("ok").asBoolean(), broken.toString());

        JsonNode book = get("/book/DEMO");
        assertEquals("100.10", book.get("asks").get(0).get(0).asText());
        assertEquals(70, book.get("asks").get(0).get(1).asLong());
        assertEquals("100.10", book.get("quote").get("ask").asText(), "a round lot of one lot quotes the best level: " + book);
        assertEquals(70, book.get("quote").get("askQty").asLong());
        assertEquals(1, book.get("roundLot").asLong());

        post("/clock", "{\"to\": \"16:10:00\"}");
        maker.close();

        // The journal is a scenario: replaying it reproduces the live session's events exactly.
        String journal = text("/journal");
        Scenario replay = ScenarioParser.parse(journal, null);
        ScenarioRunner.Result replayed = ScenarioRunner.run(replay);
        assertNull(replayed.error(), replayed.error());
        List<String> liveEvents = live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList());
        List<String> replayEvents = replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList();
        assertEquals(liveEvents, replayEvents);
        assertTrue(liveEvents.stream().anyMatch(e -> e.contains("\"type\":\"Trade\"")));
    }

    @Test
    void rejectsUnknownRoutesAndBadBodies() throws Exception {
        assertEquals(404, status("GET", "/nowhere", null));
        assertEquals(400, status("POST", "/steps", "{not yaml: ["));
        assertEquals(400, status("POST", "/clock", "{}"));
        assertEquals(200, status("GET", "/", null));
    }

    @Test
    void auctionFillsReachAStandardFixClient() throws Exception {
        FixClient buyer = connect("BUYER");
        FixClient seller = connect("SELLER");
        assertTrue(post("/steps", "{\"halt\": \"DEMO\"}").get("ok").asBoolean());
        seller.send(newOrder("S1", '2', 100, "100.00"));
        buyer.send(newOrder("B1", '1', 100, "100.00"));
        assertEquals('0', seller.next(MsgType.EXECUTION_REPORT).getChar(150));
        assertEquals('0', buyer.next(MsgType.EXECUTION_REPORT).getChar(150));
        assertTrue(post("/steps", "{\"resume\": \"DEMO\"}").get("ok").asBoolean());
        Message fill = buyer.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150));
        assertEquals('2', fill.getChar(39));
        assertFalse(fill.isSetField(851), "FIX 4.4 has no LastLiquidityInd value for auctions");
        assertEquals('F', seller.next(MsgType.EXECUTION_REPORT).getChar(150));
    }

    @Test
    void replacesThatCannotBeHonouredAreRejectedNotIgnored() throws Exception {
        FixClient client = connect("ALGO");
        client.send(newOrder("F1", '1', 100, "99.00"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));

        Message fractional = replace("F1", "F2", "50.5", "99.00");
        client.send(fractional);
        Message reject = client.next(MsgType.ORDER_CANCEL_REJECT);
        assertEquals("F2", reject.getString(11));
        assertEquals('2', reject.getChar(434));
        assertTrue(reject.getString(58).contains("OrderQty"), reject.getString(58));

        Message toMarket = replace("F1", "F3", "100", "99.00");
        toMarket.setChar(40, '1');
        client.send(toMarket);
        assertTrue(client.next(MsgType.ORDER_CANCEL_REJECT).getString(58).contains("OrdType"));

        client.send(replace("F1", "F4", "80", "99.00"));
        Message replaced = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150));
        assertEquals("80", replaced.getString(38));
    }

    @Test
    void orderStatusRequestsReportTheCurrentStateOfAnyOfTheOrdersIds() throws Exception {
        FixClient client = connect("OMS");
        client.send(newOrder("Q1", '1', 100, "99.00"));
        Message ack = client.next(MsgType.EXECUTION_REPORT);
        client.send(replace("Q1", "Q1-r", "80", "99.00"));
        assertEquals('5', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        String journal = text("/journal");

        client.send(statusRequest("Q1", null, "R1"));         // the original ClOrdID still finds the order
        Message status = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('I', status.getChar(150));
        assertEquals('0', status.getChar(39));
        assertEquals("R1", status.getString(790));
        assertEquals("Q1-r", status.getString(11), "the order's current ClOrdID");
        assertEquals(ack.getString(37), status.getString(37));
        assertEquals("80", status.getString(151));

        client.send(statusRequest("whatever", ack.getString(37), null)); // OrderID wins
        assertEquals("Q1-r", client.next(MsgType.EXECUTION_REPORT).getString(11));

        client.send(statusRequest("NOPE", null, "R3"));
        Message unknown = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('I', unknown.getChar(150));
        assertEquals('8', unknown.getChar(39));
        assertEquals("R3", unknown.getString(790));

        FixClient other = connect("OTHER");
        other.send(statusRequest("x", ack.getString(37), null)); // someone else's order is unknown to you
        assertEquals('8', other.next(MsgType.EXECUTION_REPORT).getChar(39));
        assertEquals(steps(journal), steps(text("/journal")), "status requests are read-only and not journaled");
    }

    @Test
    void massCancelByInstrumentAndSideThenEverything() throws Exception {
        FixClient client = connect("MM");
        client.send(newOrder("B1", '1', 10, "99.00"));
        client.send(newOrder("B2", '1', 10, "98.00"));
        client.send(newOrder("S1", '2', 10, "101.00"));
        for (int i = 0; i < 3; i++) assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));

        client.send(massCancel("MC1", '1', "DEMO", '1'));
        List<String> cancelled = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Message er = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('4', er.getChar(150));
            cancelled.add(er.getString(11));
        }
        assertEquals(List.of("B1", "B2"), cancelled);
        Message report = client.next(MsgType.ORDER_MASS_CANCEL_REPORT);
        assertEquals("MC1", report.getString(11));
        assertEquals('1', report.getChar(531));
        assertEquals(2, report.getInt(533));

        client.send(massCancel("MC2", '7', null, null));
        assertEquals("S1", client.next(MsgType.EXECUTION_REPORT).getString(11));
        assertEquals(1, client.next(MsgType.ORDER_MASS_CANCEL_REPORT).getInt(533));

        client.send(massCancel("MC3", '7', null, null));
        assertEquals(0, client.next(MsgType.ORDER_MASS_CANCEL_REPORT).getInt(533), "nothing left to cancel");

        client.send(massCancel("MC4", '1', "NOPE", null));
        Message rejected = client.next(MsgType.ORDER_MASS_CANCEL_REPORT);
        assertEquals('0', rejected.getChar(531));
        assertEquals('1', rejected.getChar(532));

        String journal = text("/journal");
        assertTrue(journal.contains("cancelAll"), journal);
        assertTrue(journal.contains("MASS_CANCEL"), journal);
        JsonNode order = awaitOrder("MM", "B1", "CANCELLED");
        assertTrue(order.get("explanation").toString().contains("mass cancel"), order.toString());
    }

    private static String steps(String journal) {
        return journal.substring(journal.indexOf("steps:"));
    }

    private static Message statusRequest(String clOrdId, String orderId, String reqId) {
        quickfix.fix44.OrderStatusRequest request = new quickfix.fix44.OrderStatusRequest();
        request.setString(11, clOrdId);
        if (orderId != null) request.setString(37, orderId);
        if (reqId != null) request.setString(790, reqId);
        request.setString(55, "DEMO");
        request.setChar(54, '1');
        return request;
    }

    private static Message massCancel(String clOrdId, char type, String symbol, Character side) {
        quickfix.fix44.OrderMassCancelRequest request = new quickfix.fix44.OrderMassCancelRequest();
        request.setString(11, clOrdId);
        request.setChar(530, type);
        if (symbol != null) request.setString(55, symbol);
        if (side != null) request.setChar(54, side);
        request.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        return request;
    }

    @Test
    void messagesOverTheParticipantsRateAreRejected() throws Exception {
        FixClient client = connect("BURSTY");
        client.send(newOrder("T1", '1', 10, "99.00"));
        client.send(newOrder("T2", '1', 10, "99.00"));
        client.send(newOrder("T3", '1', 10, "99.00"));
        client.send(cancel("T1", "T1-c"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message rejected = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("T3", rejected.getString(11));
        assertEquals('8', rejected.getChar(150));
        assertEquals(99, rejected.getInt(103), "other");
        assertEquals("THROTTLED: Message rate exceeds 2 per second", rejected.getString(58));
        Message cancelReject = client.next(MsgType.ORDER_CANCEL_REJECT);
        assertEquals(99, cancelReject.getInt(102), "other");
        assertEquals("THROTTLED: Message rate exceeds 2 per second", cancelReject.getString(58));

        // One virtual second later the window is empty again.
        assertTrue(post("/clock", "{\"to\": \"09:31:01\"}").get("ok").asBoolean());
        client.send(cancel("T1", "T1-c2"));
        assertEquals('4', client.next(MsgType.EXECUTION_REPORT).getChar(150));
    }

    @Test
    void aLostAckIsRecoveredWithAnOrderStatusRequest() throws Exception {
        FixClient client = connect("LOSSY");
        assertTrue(post("/faults", "{\"by\": \"LOSSY\", \"dropNext\": 1}").get("ok").asBoolean());
        client.send(newOrder("L1", '1', 10, "99.00"));
        awaitOrder("LOSSY", "L1", "NEW");
        assertNull(client.inbox.poll(300, TimeUnit.MILLISECONDS), "the ack was lost");

        client.send(statusRequest("L1", null, "where-is-L1"));
        Message status = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('I', status.getChar(150));
        assertEquals('0', status.getChar(39), "the venue has the order even though the client never heard");

        client.send(newOrder("L2", '1', 10, "99.00"));
        assertEquals("L2", client.next(MsgType.EXECUTION_REPORT).getString(11), "only one message was dropped");
    }

    @Test
    void aDuplicatedReportArrivesTwiceWithTheSameExecIdAndPossResend() throws Exception {
        post("/steps", "{\"sell\": {\"id\": \"A1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.10\"}}");
        FixClient client = connect("DUPED");
        assertTrue(post("/faults", "{\"by\": \"DUPED\", \"duplicateNext\": 2}").get("ok").asBoolean());
        client.send(newOrder("D1", '1', 10, "100.10"));
        Message ack = client.next(MsgType.EXECUTION_REPORT);
        Message ackAgain = client.next(MsgType.EXECUTION_REPORT);
        Message fill = client.next(MsgType.EXECUTION_REPORT);
        Message fillAgain = client.next(MsgType.EXECUTION_REPORT);
        assertFalse(ack.getHeader().isSetField(97));
        assertTrue(ackAgain.getHeader().getBoolean(97), "the copy is marked PossResend");
        assertEquals(ack.getString(17), ackAgain.getString(17), "and has the same ExecID");
        assertEquals('F', fill.getChar(150));
        assertEquals(fill.getString(17), fillAgain.getString(17));
        assertTrue(fillAgain.getHeader().getBoolean(97));
        assertTrue(ackAgain.getHeader().getInt(34) > ack.getHeader().getInt(34), "with its own sequence number");

        client.send(newOrder("D2", '1', 10, "99.00"));
        assertEquals("D2", client.next(MsgType.EXECUTION_REPORT).getString(11));
        assertNull(client.inbox.poll(300, TimeUnit.MILLISECONDS), "only the next two reports were duplicated");
        assertTrue(post("/steps", "{\"expect\": {\"positions\": {\"DUPED\": {\"DEMO\": 10}}}}").get("ok").asBoolean(),
            "the venue filled once");
    }

    @Test
    void aDroppedConnectionCancelsOrdersAndTheClientCanReconnect() throws Exception {
        assertEquals(409, status("POST", "/faults", "{\"by\": \"NOBODY\", \"disconnect\": true}"));
        FixClient client = connect("FLAKY");
        client.send(newOrder("K1", '1', 10, "99.00"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));

        assertTrue(post("/faults", "{\"by\": \"FLAKY\", \"disconnect\": true}").get("ok").asBoolean());
        assertTrue(client.logouts.tryAcquire(5, TimeUnit.SECONDS), "client saw the connection drop");
        awaitOrder("FLAKY", "K1", "CANCELLED");
        assertTrue(client.logons.tryAcquire(10, TimeUnit.SECONDS), "client reconnected");

        client.send(statusRequest("K1", null, null));
        assertEquals('4', client.next(MsgType.EXECUTION_REPORT).getChar(39), "status after reconnect: cancelled");
        assertTrue(text("/journal").contains("CANCEL_ON_DISCONNECT"));
    }

    @Test
    void aPhaseChangeAloneReachesBothKindsOfSubscriber() throws Exception {
        post("/steps", "{\"buy\": {\"id\": \"P1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"99.00\"}}");
        FixClient full = connect("PHASE-FULL");
        FixClient inc = connect("PHASE-INC");
        full.send(marketDataRequest("F", '1', 1, "0"));
        Message request = marketDataRequest("I", '1', 1, "0");
        request.setInt(265, 1);
        inc.send(request);
        assertEquals("3", full.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH).getGroup(1, 268).getString(625));
        inc.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);

        post("/steps", "{\"halt\": \"DEMO\"}");                   // the bid itself does not change
        assertEquals("7", full.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH).getGroup(1, 268).getString(625));
        Group change = inc.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH).getGroup(1, 268);
        assertEquals('1', change.getChar(279));
        assertEquals("7", change.getString(625));
    }

    @Test
    void securityStatusFollowsHaltsInterruptionsAndTheClose() throws Exception {
        FixClient client = connect("STATUS");
        client.send(securityStatusRequest("S1", "DEMO", '1'));
        Message now = client.next(MsgType.SECURITY_STATUS);
        assertEquals("S1", now.getString(324));
        assertEquals(17, now.getInt(326), "ready to trade");
        assertEquals("3", now.getString(625));

        post("/steps", "{\"halt\": \"DEMO\"}");
        Message halted = client.next(MsgType.SECURITY_STATUS);
        assertEquals(2, halted.getInt(326));
        assertEquals("7", halted.getString(625));
        post("/steps", "{\"resume\": \"DEMO\"}");
        assertEquals(3, client.next(MsgType.SECURITY_STATUS).getInt(326), "resume, after the re-opening auction");

        client.send(securityStatusRequest("S2", "NOPE", '0'));
        Message unknown = client.next(MsgType.SECURITY_STATUS);
        assertEquals(20, unknown.getInt(326));
        assertEquals("Unknown symbol NOPE", unknown.getString(58));

        // A volatility interruption is a halt with an auction at its end; trading then resumes.
        client.send(securityStatusRequest("S3", "VOLA", '1'));
        assertEquals(17, client.next(MsgType.SECURITY_STATUS).getInt(326));
        post("/steps", "[{\"sell\": {\"id\": \"V1\", \"by\": \"MM\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"102.00\"}},"
            + "{\"buy\": {\"id\": \"V2\", \"by\": \"FUND\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"102.00\"}}]");
        Message interrupted = client.next(MsgType.SECURITY_STATUS);
        assertEquals(2, interrupted.getInt(326));
        assertEquals("9", interrupted.getString(625));
        assertTrue(interrupted.getString(58).contains("at 09:31:30"), interrupted.getString(58));
        post("/clock", "{\"to\": \"09:31:30\"}");
        assertEquals(3, client.next(MsgType.SECURITY_STATUS).getInt(326));

        // Unsubscribed from DEMO: its halt is not reported; VOLA's closing call and close are.
        client.send(securityStatusRequest("S1", "DEMO", '2'));
        post("/steps", "{\"halt\": \"DEMO\"}");
        FixClient old = new FixClient("OLD-STATUS", live.fixPort(), "FIX.4.2");
        clients.add(old);
        old.send(securityStatusRequest("O1", "VOLA", '1'));
        assertEquals(17, old.next(MsgType.SECURITY_STATUS).getInt(326));
        post("/clock", "{\"to\": \"17:00:00\"}");
        Message closingCall = client.next(MsgType.SECURITY_STATUS);
        assertEquals(21, closingCall.getInt(326), "pre-open: orders collect for an auction");
        assertEquals("4", closingCall.getString(625));
        Message closed = client.next(MsgType.SECURITY_STATUS);
        assertEquals(18, closed.getInt(326));
        assertEquals("5", closed.getString(625));
        assertNull(client.inbox.poll(300, TimeUnit.MILLISECONDS), "nothing about DEMO");
        Message oldCall = old.next(MsgType.SECURITY_STATUS);           // arrives only if valid FIX 4.2
        assertFalse(oldCall.isSetField(326), "FIX 4.2 has no pre-open status");
        assertEquals(18, old.next(MsgType.SECURITY_STATUS).getInt(326));
    }

    @Test
    void dropCopySessionsGetCopiesOfTheReportsTheyCover() throws Exception {
        FixClient risk = connect("RISK");
        FixClient desk = new FixClient("DESK", live.fixPort(), "FIX.4.2");
        clients.add(desk);
        FixClient trader = connect("TRADER1");
        trader.send(newOrder("T1", '1', 10, "100.00"));
        Message ack = trader.next(MsgType.EXECUTION_REPORT);
        Message riskAck = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals("TRADER1", riskAck.getHeader().getString(115), "OnBehalfOfCompID names the owner");
        assertTrue(riskAck.getBoolean(797), "CopyMsgIndicator");
        assertEquals(ack.getString(17), riskAck.getString(17), "same ExecID as the original");
        assertEquals("T1", riskAck.getString(11));
        Message deskAck = desk.next(MsgType.EXECUTION_REPORT);       // arrives only if valid FIX 4.2
        assertEquals("TRADER1", deskAck.getHeader().getString(115));
        assertFalse(deskAck.isSetField(797), "not in FIX 4.2");

        // MM has no FIX session; RISK still gets its reports. DESK only covers TRADER1.
        post("/steps", "{\"sell\": {\"id\": \"M1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.00\"}}");
        assertEquals('F', trader.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message mmAck = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals("MM", mmAck.getHeader().getString(115));
        assertEquals('0', mmAck.getChar(150));
        Message mmFill = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals("MM", mmFill.getHeader().getString(115));
        assertEquals('F', mmFill.getChar(150));
        assertEquals("TRADER1", risk.next(MsgType.EXECUTION_REPORT).getHeader().getString(115));
        Message deskFill = desk.next(MsgType.EXECUTION_REPORT);
        assertEquals("TRADER1", deskFill.getHeader().getString(115));
        assertEquals('2', deskFill.getChar(150), "FIX 4.2 fill");
        assertNull(desk.inbox.poll(300, TimeUnit.MILLISECONDS), "nothing about MM");

        // A drop copy session's own orders are not copied to itself.
        risk.send(newOrder("R1", '1', 10, "99.00"));
        Message own = risk.next(MsgType.EXECUTION_REPORT);
        assertFalse(own.getHeader().isSetField(115));
        assertNull(risk.inbox.poll(300, TimeUnit.MILLISECONDS));
    }

    @Test
    void aGtcOrderLivesIntoTheNextDayWhoseDateTheReportsCarry() throws Exception {
        FixClient client = connect("OVERNIGHT");
        Message gtc = newOrder("G1", '1', 10, "99.00");
        gtc.setChar(59, '1');
        client.send(gtc);
        Message ack = client.next(MsgType.EXECUTION_REPORT);
        client.send(newOrder("D1", '1', 10, "98.00"));
        client.next(MsgType.EXECUTION_REPORT);

        assertTrue(post("/steps", "{\"nextDay\": true}").get("ok").asBoolean());
        Message expired = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("D1", expired.getString(11));
        assertEquals('C', expired.getChar(150), "the day order expired at the close");
        assertTrue(post("/steps", "{\"expect\": {\"orders\": {\"OVERNIGHT/G1\": \"NEW\"}, \"phase\": {\"DEMO\": \"OPENING_CALL\"}}}")
            .get("ok").asBoolean(), "the GTC order carried over into day 2's opening call");
        assertEquals(2, Json.JSON.readTree(text("/state")).get("day").asInt());

        client.send(newOrder("G2", '1', 10, "99.00"));
        Message dayTwo = client.next(MsgType.EXECUTION_REPORT);
        assertEquals(DAY_ONE, ack.getUtcTimeStamp(60).toLocalDate());
        assertEquals(DAY_ONE.plusDays(1), dayTwo.getUtcTimeStamp(60).toLocalDate(), "TransactTime is on the next date");
        assertEquals(java.time.LocalTime.of(8, 0), dayTwo.getUtcTimeStamp(60).toLocalTime());

        // The journal replays across the day boundary to the same events.
        Scenario replay = ScenarioParser.parse(text("/journal"), null);
        ScenarioRunner.Result replayed = ScenarioRunner.run(replay);
        assertTrue(replayed.passed(), replayed.failures() + " " + replayed.error());
        List<String> liveEvents = live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList());
        assertEquals(liveEvents, replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList());
    }

    @Test
    void dropCopySessionsSurviveResetsAndKeepTheirFaultsToThemselves() throws Exception {
        FixClient risk = connect("RISK");
        FixClient trader = connect("TRADER1");
        // A reject by the gateway itself (fractional quantity) is copied like a venue reject.
        Message fractional = newOrder("T0", '1', 10, "99.00");
        fractional.setString(38, "10.5");
        trader.send(fractional);
        assertEquals('8', trader.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message copiedReject = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', copiedReject.getChar(150));
        assertEquals("TRADER1", copiedReject.getHeader().getString(115));

        // RISK's own faults are about RISK's own orders: TRADER1's copy still arrives, once.
        post("/faults", "{\"by\": \"RISK\", \"dropNext\": 1, \"duplicateNext\": 1}");
        trader.send(newOrder("T1", '1', 10, "99.00"));
        trader.next(MsgType.EXECUTION_REPORT);
        Message copy = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals("T1", copy.getString(11));
        assertFalse(copy.getHeader().isSetField(97));
        risk.send(newOrder("R1", '1', 10, "98.00"));                  // RISK's own ack is the one dropped...
        risk.send(newOrder("R2", '1', 10, "98.00"));                  // ...and its next one duplicated
        Message own = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals("R2", own.getString(11));
        assertEquals(own.getString(17), risk.next(MsgType.EXECUTION_REPORT).getString(17));

    }

    @Test
    void aDropCopySessionIsAConfiguredParticipantThatSurvivesResets() throws Exception {
        // On a venue that only admits configured participants.
        live.close();
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder().instrument(ServerOptions.demoVenue().instruments().get(0))
            .participant(limitforge.core.Participant.of("TRADER1")).autoRegister(false).startTime(java.time.LocalTime.of(8, 0)).build();
        options.fixPort = 0;
        options.httpPort = 0;
        options.addDropCopy("RISK");
        live = LiveVenue.start(options);
        FixClient risk = connect("RISK");
        post("/reset", "{}");
        risk.send(newOrder("R3", '1', 10, "98.00"));
        Message afterReset = risk.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', afterReset.getChar(150), afterReset.toString());
        ScenarioRunner.Result replayed = ScenarioRunner.run(ScenarioParser.parse(text("/journal"), null));
        List<String> liveEvents = live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList());
        assertEquals(liveEvents, replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList(),
            "the journal's configuration includes the drop copy session");
    }

    @Test
    void fixDatesFollowTheTradingCalendar() throws Exception {
        // First trading day Friday 8 January 2027; Monday the 11th is a holiday.
        live.close();
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder().instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(9, 31))
            .calendar(new limitforge.core.TradingCalendar(java.time.LocalDate.of(2027, 1, 8), java.util.Set.of(java.time.LocalDate.of(2027, 1, 11)),
                java.util.Map.of(java.time.LocalDate.of(2027, 1, 12), java.time.LocalTime.of(13, 0))))
            .build();
        options.date = java.time.LocalDate.of(2027, 1, 8);
        options.fixPort = 0;
        options.httpPort = 0;
        live = LiveVenue.start(options);
        FixClient client = connect("DATED");

        client.send(newOrder("D1", '1', 10, "99.00"));
        assertEquals(java.time.LocalDateTime.of(2027, 1, 8, 9, 31), client.next(MsgType.EXECUTION_REPORT).getUtcTimeStamp(60));
        // An expiry on a weekend or holiday is refused, not moved to another date.
        Message weekend = newOrder("W1", '1', 10, "98.00");
        weekend.setChar(59, '6');
        weekend.setString(432, "20270109");
        client.send(weekend);
        Message refused = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', refused.getChar(150));
        assertEquals("ExpireDate(432) 2027-01-09 is a saturday, not a trading day", refused.getString(58));
        Message holiday = newOrder("W2", '1', 10, "98.00");
        holiday.setChar(59, '6');
        holiday.setUtcTimeStamp(126, java.time.LocalDateTime.of(2027, 1, 11, 10, 0), true);
        client.send(holiday);
        refused = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', refused.getChar(150));
        assertEquals("ExpireTime(126) 2027-01-11 is a holiday, not a trading day", refused.getString(58));
        // Good till Friday 12:00; a replace may not move it to Saturday.
        Message friday = newOrder("G1", '1', 10, "98.00");
        friday.setChar(59, '6');
        friday.setUtcTimeStamp(126, java.time.LocalDateTime.of(2027, 1, 8, 12, 0), true);
        client.send(friday);
        client.next(MsgType.EXECUTION_REPORT);
        Message move = replace("G1", "G1R", "10", "98.00");
        move.setChar(59, '6');
        move.setUtcTimeStamp(126, java.time.LocalDateTime.of(2027, 1, 9, 9, 0), true);
        client.send(move);
        assertEquals("G1R", client.next(MsgType.ORDER_CANCEL_REJECT).getString(11));
        // Good till Tuesday 10:00, the second trading day.
        Message tuesday = newOrder("G2", '1', 10, "97.00");
        tuesday.setChar(59, '6');
        tuesday.setUtcTimeStamp(126, java.time.LocalDateTime.of(2027, 1, 12, 10, 0), true);
        client.send(tuesday);
        assertEquals(java.time.LocalDateTime.of(2027, 1, 12, 10, 0), client.next(MsgType.EXECUTION_REPORT).getUtcTimeStamp(126));

        post("/steps", "{\"nextDay\": true}");
        List<String> ended = new ArrayList<>();
        ended.add(client.next(MsgType.EXECUTION_REPORT).getString(11));
        ended.add(client.next(MsgType.EXECUTION_REPORT).getString(11));
        assertEquals(List.of("G1", "D1"), ended, "the order good till Friday noon, then the day order at the close");
        post("/clock", "{\"to\": \"10:00:00\"}");
        Message expired = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("G2", expired.getString(11));
        JsonNode state = Json.JSON.readTree(text("/state"));
        assertEquals("13:00:00", state.get("close").asText(), "Tuesday is an early close day");
        assertEquals("12:55:00", state.get("closingCall").asText());
        Message sessionRequest = new quickfix.fix44.TradingSessionStatusRequest();
        sessionRequest.setString(335, "EARLY");
        sessionRequest.setChar(263, '0');
        client.send(sessionRequest);
        Message session = client.next(MsgType.TRADING_SESSION_STATUS);
        assertEquals(java.time.LocalDateTime.of(2027, 1, 12, 13, 0), session.getUtcTimeStamp(344), "the early close over FIX");
        assertEquals(java.time.LocalDateTime.of(2027, 1, 12, 12, 55), session.getUtcTimeStamp(343));
        assertEquals(java.time.LocalDateTime.of(2027, 1, 12, 10, 0), expired.getUtcTimeStamp(60),
            "day 2 is Tuesday: the weekend and Monday's holiday are skipped");

        // The journal keeps the calendar.
        Scenario journal = ScenarioParser.parse(text("/journal"), null);
        assertEquals(java.time.LocalDate.of(2027, 1, 8), journal.config().calendar().firstDate());
        assertEquals(java.util.Set.of(java.time.LocalDate.of(2027, 1, 11)), journal.config().calendar().holidays());
        assertEquals(java.util.Map.of(java.time.LocalDate.of(2027, 1, 12), java.time.LocalTime.of(13, 0)),
            journal.config().calendar().earlyCloses());
    }

    @Test
    void anExtendedInterruptionIsReportedAndOnlyContinuousTradingResumes() throws Exception {
        FixClient client = connect("STATUS2");
        client.send(securityStatusRequest("V", "VOLA", '1'));
        assertEquals(17, client.next(MsgType.SECURITY_STATUS).getInt(326));
        post("/steps", "[{\"sell\": {\"id\": \"V1\", \"by\": \"MM\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"106.00\"}},"
            + "{\"buy\": {\"id\": \"V2\", \"by\": \"FUND\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"106.00\"}}]");
        assertTrue(client.next(MsgType.SECURITY_STATUS).getString(58).contains("at 09:31:30"));
        post("/clock", "{\"to\": \"09:31:30\"}");          // 106 is outside the 5% static range: extended
        Message extended = client.next(MsgType.SECURITY_STATUS);
        assertEquals(2, extended.getInt(326));
        assertTrue(extended.getString(58).contains("extended until resumed"), extended.getString(58));
        post("/steps", "{\"resume\": \"VOLA\"}");
        assertEquals(3, client.next(MsgType.SECURITY_STATUS).getInt(326), "continuous trading resumes");

        // An interrupted opening auction that ends in continuous trading starts it: ready to trade, not resume.
        post("/reset", "{}");
        assertEquals(21, client.next(MsgType.SECURITY_STATUS).getInt(326), "after a reset: the opening call");
        post("/steps", "[{\"sell\": {\"id\": \"O1\", \"by\": \"MM\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"106.00\"}},"
            + "{\"buy\": {\"id\": \"O2\", \"by\": \"FUND\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"106.00\"}},"
            + "{\"at\": \"09:31:00\"}, {\"resume\": \"VOLA\"}]");
        assertEquals(2, client.next(MsgType.SECURITY_STATUS).getInt(326));
        assertTrue(client.next(MsgType.SECURITY_STATUS).getString(58).contains("extended until resumed"));
        assertEquals(17, client.next(MsgType.SECURITY_STATUS).getInt(326));
    }

    @Test
    void aStopOrderIsRestatedWhenTriggeredAndThenFills() throws Exception {
        post("/steps", "[{\"sell\": {\"id\": \"A1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.10\"}},"
            + "{\"sell\": {\"id\": \"A2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.20\"}}]");
        FixClient client = connect("STOPPER");
        Message stop = newOrder("ST1", '1', 10, "100.00");
        stop.setChar(40, '3');
        stop.removeField(44);
        stop.setString(99, "100.10");
        client.send(stop);
        Message ack = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', ack.getChar(150));
        assertEquals('3', ack.getChar(40));
        assertEquals("100.10", ack.getString(99));
        assertFalse(ack.isSetField(44));

        Message noStopPrice = newOrder("ST2", '1', 10, "100.00");
        noStopPrice.setChar(40, '4');
        client.send(noStopPrice);
        Message rejected = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', rejected.getChar(150));
        assertTrue(rejected.getString(58).startsWith("INVALID_STOP_PRICE"), rejected.getString(58));

        post("/steps", "{\"buy\": {\"id\": \"B1\", \"by\": \"FUND\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.10\"}}");
        Message restated = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('D', restated.getChar(150), "FIX 4.4 has no ExecType for a triggered stop");
        assertEquals(8, restated.getInt(378));
        assertEquals("TRIGGERED at 100.10", restated.getString(58));
        Message fill = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150));
        assertEquals("100.20", fill.getString(31));
        assertEquals('3', fill.getChar(40));

        // A FIX 4.2 session gets the same restatement, without the ExecRestatementReason 4.2 lacks.
        FixClient old = new FixClient("OLD-STOP", live.fixPort(), "FIX.4.2");
        clients.add(old);
        Message oldStop = newOrder("OS1", '1', 10, "100.00");
        oldStop.setChar(21, '1');                                       // HandlInst: required in 4.2
        oldStop.setChar(40, '3');
        oldStop.removeField(44);
        oldStop.setString(99, "100.30");
        old.send(oldStop);
        assertEquals('0', old.next(MsgType.EXECUTION_REPORT).getChar(150));
        post("/steps", "[{\"sell\": {\"id\": \"A3\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 20, \"price\": \"100.30\"}},"
            + "{\"buy\": {\"id\": \"B2\", \"by\": \"FUND\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.30\"}}]");
        Message oldRestated = old.next(MsgType.EXECUTION_REPORT);   // arrives only if valid FIX 4.2
        assertEquals('D', oldRestated.getChar(150));
        assertFalse(oldRestated.isSetField(378));
        assertEquals('2', old.next(MsgType.EXECUTION_REPORT).getChar(150), "then the fill (ExecType 2 in 4.2)");
    }

    @Test
    void aBustedTradeIsCancelledWithAReferenceToTheFill() throws Exception {
        post("/steps", "{\"sell\": {\"id\": \"A1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 30, \"price\": \"100.10\"}}");
        FixClient client = connect("BUSTEE");
        client.send(newOrder("BB1", '1', 10, "100.10"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message fill = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150));
        String trade = fill.getString(527).substring(1);
        assertEquals("T" + trade + "-B", fill.getString(17), "a fill's ExecID is derived from its trade");

        post("/steps", "{\"bust\": " + trade + "}");
        Message cancel = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('H', cancel.getChar(150));
        assertEquals(fill.getString(17), cancel.getString(19), "ExecRefID names the busted fill");
        assertEquals("BB1", cancel.getString(11));
        assertEquals(0, cancel.getInt(14), "CumQty no longer counts the busted fill");
        assertEquals(0, cancel.getInt(151), "the quantity is not reinstated");
        assertEquals('2', cancel.getChar(39), "a done order stays done");
        assertEquals(0, cancel.getInt(32));
        assertFalse(fill.getString(17).equals(cancel.getString(17)), "the trade cancel has its own ExecID");
        assertTrue(cancel.getString(58).startsWith("TRADE BUSTED: 10 @ 100.10"), cancel.getString(58));
        JsonNode positions = post("/steps", "{\"expect\": {\"positions\": {\"BUSTEE\": {\"DEMO\": 0}, \"MM\": {\"DEMO\": 0}}}}");
        assertTrue(positions.get("ok").asBoolean(), "the position is gone: " + positions);

        // FIX 4.2 has no ExecType H: the fill is cancelled with ExecTransType 1 and the same ExecRefID.
        FixClient old = new FixClient("OLD-BUST", live.fixPort(), "FIX.4.2");
        clients.add(old);
        Message oldOrder = newOrder("OB1", '1', 20, "100.10");
        oldOrder.setChar(21, '1');
        old.send(oldOrder);
        assertEquals('0', old.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message oldFill = old.next(MsgType.EXECUTION_REPORT);
        String oldTrade = oldFill.getString(17).substring(1, oldFill.getString(17).indexOf('-'));
        post("/steps", "{\"bust\": {\"trade\": " + oldTrade + "}}");
        Message oldCancel = old.next(MsgType.EXECUTION_REPORT);   // arrives only if valid FIX 4.2
        assertEquals('1', oldCancel.getChar(20));
        assertEquals('2', oldCancel.getChar(150), "ExecType is the order's status");
        assertEquals(oldFill.getString(17), oldCancel.getString(19));
        assertEquals(0, oldCancel.getInt(14));

        // After a venue reset trade ids start again, but ExecIDs in the same FIX session must not repeat.
        post("/reset", "{}");
        post("/clock", "{\"to\": \"09:31:00\"}");
        post("/steps", "{\"sell\": {\"id\": \"A1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.10\"}}");
        client.send(newOrder("BB2", '1', 10, "100.10"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message fillAfterReset = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("T1", fillAfterReset.getString(527), "trade ids restart with the venue");
        assertNotEquals(fill.getString(17), fillAfterReset.getString(17), "ExecIDs do not");
        assertEquals("T1-B.1", fillAfterReset.getString(17), "T<trade>-<side>, then the number of resets");
        post("/steps", "{\"bust\": 1}");
        assertEquals(fillAfterReset.getString(17), client.next(MsgType.EXECUTION_REPORT).getString(19));

        JsonNode again = post("/steps", "{\"bust\": " + trade + "}");
        assertFalse(again.get("ok").asBoolean());
        assertTrue(again.toString().contains("already busted"), again.toString());
    }

    @Test
    void aVolatilityInterruptionReachesOrderEntryAndMarketData() throws Exception {
        post("/steps", "{\"sell\": {\"id\": \"V1\", \"by\": \"MM\", \"symbol\": \"VOLA\", \"qty\": 10, \"price\": \"102.00\"}}");
        FixClient client = connect("JUMPY");
        client.send(marketDataRequest("VOLA", "V", '1', 1, "01A"));
        assertEquals("3", client.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH).getGroup(1, 268).getString(625));

        // 102.00 is 2% from the reference 100.00, outside VOLA's 1% dynamic range: an IOC is cancelled...
        Message ioc = newOrder("VOLA", "V-IOC", '1', 10, "102.00");
        ioc.setChar(59, '3');
        client.send(ioc);
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message cancelled = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('4', cancelled.getChar(150));
        assertEquals("OUTSIDE_PRICE_RANGE", cancelled.getString(58));

        // ...a day order interrupts trading and waits for the interruption's auction.
        client.send(newOrder("VOLA", "V-DAY", '1', 10, "102.00"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        Message snapshot = client.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertTrue(snapshot.getInt(268) > 0, snapshot.toString());
        for (int i = 1; i <= snapshot.getInt(268); i++) {
            assertEquals("9", snapshot.getGroup(i, 268).getString(625), "unscheduled intraday auction: " + snapshot);
        }
        assertTrue(text("/state").contains("VOLATILITY_INTERRUPTION"), text("/state"));

        assertTrue(post("/clock", "{\"to\": \"09:31:30\"}").get("ok").asBoolean());
        Message fill = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150));
        assertEquals("102.00", fill.getString(31));
        assertFalse(fill.isSetField(851), "auction fills carry no LastLiquidityInd, as for scheduled auctions");
    }

    @Test
    void malformedStatusAndMassCancelRequestsStillGetAValidAnswer() throws Exception {
        FixClient client = connect("ODD");
        client.send(statusRequest("Z1", "99999999999999999999", "huge"));
        Message unknown = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', unknown.getChar(39));
        assertEquals("huge", unknown.getString(790));

        client.send(massCancel("MC1", '7', null, '5'));             // sell short: valid FIX, not supported here
        Message rejected = client.next(MsgType.ORDER_MASS_CANCEL_REPORT); // a strict client parsed it
        assertEquals('0', rejected.getChar(531));
        assertEquals('0', rejected.getChar(532));
    }

    @Test
    void aFix42ClientGetsFix42Messages() throws Exception {
        FixClient old = new FixClient("OLD-OMS", live.fixPort(), "FIX.4.2");
        clients.add(old);
        Message order = newOrder("A1", '1', 100, "100.00");
        order.setChar(21, '1');                                         // HandlInst: required in 4.2
        old.send(order);
        Message ack = old.next(MsgType.EXECUTION_REPORT);              // arrives only if valid FIX 4.2
        assertEquals("FIX.4.2", ack.getHeader().getString(8));
        assertEquals('0', ack.getChar(20), "ExecTransType new");
        assertEquals('0', ack.getChar(150));

        post("/steps", "{\"sell\": {\"id\": \"S1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 40, \"price\": \"100.00\"}}");
        Message partial = old.next(MsgType.EXECUTION_REPORT);
        assertEquals('1', partial.getChar(150), "4.2 partial fill, not 4.4 F");
        assertEquals("40", partial.getString(32));
        assertFalse(partial.isSetField(527) || partial.isSetField(851));
        post("/steps", "{\"sell\": {\"id\": \"S2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 60, \"price\": \"100.00\"}}");
        assertEquals('2', old.next(MsgType.EXECUTION_REPORT).getChar(150), "4.2 fill");

        Message onClose = newOrder("C1", '1', 10, "99.00");
        onClose.setChar(21, '1');
        onClose.setChar(40, 'B');                                       // limit on close
        onClose.removeField(59);
        old.send(onClose);
        Message held = old.next(MsgType.EXECUTION_REPORT);
        assertEquals('B', held.getChar(40));
        assertFalse(held.isSetField(59), "4.2 has no TimeInForce 7");
        assertTrue(post("/steps", "[{\"expect\": {\"orders\": {\"OLD-OMS/C1\": {\"tif\": \"AT_THE_CLOSE\"}}}}]").get("ok").asBoolean());

        Message status = new Message();
        status.getHeader().setString(35, "H");
        status.setString(11, "C1");
        status.setString(55, "DEMO");
        status.setChar(54, '1');
        old.send(status);
        Message answer = old.next(MsgType.EXECUTION_REPORT);
        assertEquals('3', answer.getChar(20), "ExecTransType status");
        assertEquals('0', answer.getChar(150), "ExecType = the order's status");

        Message collar = newOrder("X1", '1', 10, "150.00");             // outside the collar: code with no 4.2 value
        collar.setChar(21, '1');
        old.send(collar);
        Message rejected = old.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', rejected.getChar(150));
        assertEquals(0, rejected.getInt(103), "broker option");

        post("/steps", "{\"buy\": {\"id\": \"B9\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 5, \"price\": \"99.50\"}}");
        old.send(marketDataRequest("MD", '1', 1, "01"));
        Message snapshot = old.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertEquals("99.50", snapshot.getGroup(1, 268).getString(270));
        assertFalse(snapshot.getGroup(1, 268).isSetField(625), "TradingSessionSubID is 4.3+");
        Message incremental = marketDataRequest("MDI", '1', 1, "0");
        incremental.setInt(265, 1);
        old.send(incremental);
        old.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        post("/steps", "{\"buy\": {\"id\": \"B10\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 5, \"price\": \"99.60\"}}");
        old.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);             // subscriptions update in the order they were made
        Message x = old.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
        assertEquals(2, x.getInt(268), "new 99.60, delete 99.50 (depth 1)");
    }

    @Test
    void icebergsOverFixShowOnlyTheirPeak() throws Exception {
        FixClient client = connect("ICY");
        Message iceberg = newOrder("I1", '2', 300, "100.50");
        iceberg.setString(111, "100");
        client.send(iceberg);
        Message ack = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("100", ack.getString(111), "MaxFloor echoed");
        assertTrue(post("/steps", "[{\"expect\": {\"book\": {\"DEMO\": {\"asks\": [[\"100.50\", 100]]}}}}]").get("ok").asBoolean());

        Message changeFloor = replace("I1", "I2", "300", "100.50");
        changeFloor.setChar(54, '2');
        changeFloor.setString(111, "50");
        client.send(changeFloor);
        assertTrue(client.next(MsgType.ORDER_CANCEL_REJECT).getString(58).contains("MaxFloor"));

        Message tooBig = newOrder("I3", '2', 100, "100.50");
        tooBig.setString(111, "100");
        client.send(tooBig);
        assertEquals('8', client.next(MsgType.EXECUTION_REPORT).getChar(150));
    }

    @Test
    void anOnCloseOrderSentAsOrdTypeBCanBeReplacedTheSameWay() throws Exception {
        FixClient old = new FixClient("OLD-LOC", live.fixPort(), "FIX.4.2");
        clients.add(old);
        Message onClose = newOrder("C1", '1', 10, "99.00");
        onClose.setChar(21, '1');
        onClose.setChar(40, 'B');
        onClose.removeField(59);
        old.send(onClose);
        old.next(MsgType.EXECUTION_REPORT);
        Message replace = replace("C1", "C2", "20", "99.00");
        replace.setChar(21, '1');
        replace.setChar(40, 'B');
        replace.removeField(59);
        old.send(replace);
        Message replaced = old.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150));
        assertEquals("20", replaced.getString(38));
    }

    @Test
    void goodTillDateOrdersExpireOverFix44And42() throws Exception {
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("GTD-" + version, live.fixPort(), version);
            clients.add(client);
            Message order = newOrder("G1", '1', 10, "99.00");
            order.setChar(21, '1');
            order.setChar(59, '6');
            order.setUtcTimeStamp(126, java.time.LocalDateTime.of(DAY_ONE,
                java.time.LocalTime.of(9, 45)), true);
            client.send(order);
            Message ack = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('6', ack.getChar(59), version);
            assertEquals(java.time.LocalTime.of(9, 45), ack.getUtcTimeStamp(126).toLocalTime(), version);
        }
        post("/clock", "{\"to\": \"09:45:00\"}");
        for (FixClient client : clients) {
            Message expired = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('C', expired.getChar(150));
            assertEquals('C', expired.getChar(39));
        }
    }

    @Test
    void anExpireTimeOrDateOnALaterDayIsKeptUntilThatDay() throws Exception {
        FixClient client = connect("LATER");
        java.time.LocalDate today = DAY_ONE;
        java.time.LocalDate tomorrow = today.plusDays(1);
        String tomorrowText = tomorrow.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);

        Message timed = newOrder("G1", '1', 10, "99.00");
        timed.setChar(59, '6');
        timed.setUtcTimeStamp(126, java.time.LocalDateTime.of(tomorrow, java.time.LocalTime.of(9, 45)), true);
        client.send(timed);
        Message timedAck = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', timedAck.getChar(150), timedAck.toString());
        assertEquals(java.time.LocalDateTime.of(tomorrow, java.time.LocalTime.of(9, 45)), timedAck.getUtcTimeStamp(126));

        Message dated = newOrder("G2", '1', 10, "98.00");
        dated.setChar(59, '6');
        dated.setString(432, tomorrowText);
        client.send(dated);
        Message datedAck = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('0', datedAck.getChar(150), datedAck.toString());
        assertEquals(tomorrowText, datedAck.getString(432));
        assertFalse(datedAck.isSetField(126));

        Message both = newOrder("G3", '1', 10, "98.00");
        both.setChar(59, '6');
        both.setString(432, tomorrowText);
        both.setUtcTimeStamp(126, java.time.LocalDateTime.of(today, java.time.LocalTime.of(15, 0)), true);
        client.send(both);
        Message rejected = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', rejected.getChar(150));
        assertTrue(rejected.getString(58).contains("different days"), rejected.getString(58));

        Message move = replace("G2", "G2-r", "10", "98.00");
        move.setString(432, tomorrow.plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        client.send(move);
        assertTrue(client.next(MsgType.ORDER_CANCEL_REJECT).getString(58).contains("cannot be changed"));

        // Today's 09:45 is not G1's expiry: the next report is the ack of a new order.
        post("/clock", "{\"to\": \"09:45:00\"}");
        client.send(newOrder("D1", '1', 10, "97.00"));
        assertEquals("D1", client.next(MsgType.EXECUTION_REPORT).getString(11));

        post("/steps", "{\"nextDay\": true}");
        assertEquals("D1", client.next(MsgType.EXECUTION_REPORT).getString(11), "the day order expired at the close");
        post("/clock", "{\"to\": \"09:45:00\"}");
        Message timedOut = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("G1", timedOut.getString(11));
        assertEquals('C', timedOut.getChar(150));
        post("/clock", "{\"to\": \"16:05:00\"}");
        Message endOfDay = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("G2", endOfDay.getString(11));
        assertEquals('C', endOfDay.getChar(150));
    }

    @Test
    void aLiveNextDayAtATimeBeforeTheCloseAndAnExpiryBeforeTheFirstDayReplay() throws Exception {
        FixClient client = connect("EARLY");
        java.time.LocalDate today = DAY_ONE;
        Message yesterday = newOrder("Y1", '1', 10, "99.00");
        yesterday.setChar(59, '6');
        yesterday.setUtcTimeStamp(126, java.time.LocalDateTime.of(today.minusDays(1), java.time.LocalTime.of(12, 0)), true);
        client.send(yesterday);
        Message rejected = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('8', rejected.getChar(150));
        assertTrue(rejected.getString(58).contains("before the first trading day"), rejected.getString(58));

        // Restating the expiry date alone on a replace is not a change.
        Message dated = newOrder("D1", '1', 10, "98.00");
        dated.setChar(59, '6');
        dated.setUtcTimeStamp(126, java.time.LocalDateTime.of(today.plusDays(1), java.time.LocalTime.of(11, 0)), true);
        client.send(dated);
        client.next(MsgType.EXECUTION_REPORT);
        Message restate = replace("D1", "D2", "10", "98.50");
        restate.setString(432, today.plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        client.send(restate);
        Message replaced = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150), replaced.toString());

        JsonNode rolled = post("/steps", """
            [{"buy": {"id": "G", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "99.00", "tif": "GTC"}},
             {"at": "12:00:00", "nextDay": true}]""");
        assertTrue(rolled.get("ok").asBoolean(), rolled.toString());
        assertEquals(2, Json.JSON.readTree(text("/state")).get("day").asInt());

        Scenario replay = ScenarioParser.parse(text("/journal"), null);
        ScenarioRunner.Result replayed = ScenarioRunner.run(replay);
        assertTrue(replayed.passed(), replayed.failures() + " " + replayed.error());
        List<String> liveEvents = live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList());
        assertEquals(liveEvents, replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList());
    }

    @Test
    void aCorrectedTradeIsReportedWithItsNewPriceOverFix44And42AndMarketData() throws Exception {
        FixClient feed = connect("INC-CORRECT");
        Message request = marketDataRequest("C", '1', 0, "2B");
        request.setInt(265, 1);
        feed.send(request);
        feed.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);

        // Trades and volume only: the resting order changes nothing on this feed.
        post("/steps", "{\"sell\": {\"id\": \"S\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 30, \"price\": \"100.10\"}}");
        int trade = 0;
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            trade++;
            FixClient client = new FixClient("CORR-" + version, live.fixPort(), version);
            clients.add(client);
            client.send(handled(newOrder("C1", '1', 10, "100.10")));
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message fill = client.next(MsgType.EXECUTION_REPORT);
            feed.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);

            assertTrue(post("/steps", "{\"correct\": {\"trade\": " + trade + ", \"price\": \"100.05\"}}").get("ok").asBoolean());
            Message corrected = client.next(MsgType.EXECUTION_REPORT);   // arrives only if valid for the version
            assertEquals(fill.getString(17), corrected.getString(19), version + ": ExecRefID names the corrected fill");
            assertNotEquals(fill.getString(17), corrected.getString(17), "the correction has its own ExecID");
            assertEquals("100.05", corrected.getString(31), "LastPx is the new price");
            assertEquals(10, corrected.getInt(32));
            assertEquals(10, corrected.getInt(14), "CumQty unchanged");
            assertEquals(0, new BigDecimal("100.05").compareTo(new BigDecimal(corrected.getString(6))), "AvgPx at the new price");
            assertEquals('2', corrected.getChar(39));
            if (version.equals("FIX.4.4")) {
                assertEquals('G', corrected.getChar(150));
                assertEquals("T" + trade, corrected.getString(527));
                assertTrue(corrected.getString(58).startsWith("TRADE CORRECTED: 10 @ 100.10 -> 100.05"), corrected.getString(58));
            } else {
                assertEquals('2', corrected.getChar(20), "ExecTransType 2 correct");
                assertEquals('2', corrected.getChar(150), "ExecType is the order's status");
            }

            Message change = feed.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
            Group entry = null;
            for (int i = 1; i <= change.getGroupCount(268); i++) {
                Group group = change.getGroup(i, 268);
                if (group.getChar(269) == '2') entry = group;
            }
            assertNotNull(entry, change.toString());
            assertEquals('1', entry.getChar(279), "the trade entry is changed");
            assertEquals("T" + trade, entry.getString(278));
            assertEquals("100.05", entry.getString(270));
        }
        JsonNode positions = post("/steps", "{\"expect\": {\"positions\": {\"MM\": {\"DEMO\": -20}}}}");
        assertTrue(positions.get("ok").asBoolean(), "positions are unchanged: " + positions);

        // The journal replays the corrections to the same events.
        Scenario replay = ScenarioParser.parse(text("/journal"), null);
        assertTrue(text("/journal").contains("correct:"), text("/journal"));
        ScenarioRunner.Result replayed = ScenarioRunner.run(replay);
        assertTrue(replayed.passed(), replayed.failures() + " " + replayed.error());
        assertEquals(new BigDecimal("100.05"), replayed.venue().stats("DEMO").last());
    }

    @Test
    void aBustedTradeIsWithdrawnFromIncrementalMarketData() throws Exception {
        FixClient snapshots = connect("SNAP");
        snapshots.send(marketDataRequest("F", '1', 0, "2B"));
        snapshots.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        List<FixClient> incremental = new ArrayList<>();
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("INC-" + version, live.fixPort(), version);
            clients.add(client);
            // TradeVolume (B) is FIX 4.3+.
            Message request = marketDataRequest("I", '1', 0, version.equals("FIX.4.4") ? "2B" : "2");
            request.setInt(265, 1);
            client.send(request);
            client.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
            incremental.add(client);
        }

        post("/steps", """
            [{"sell": {"id": "S", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.00"}},
             {"buy": {"id": "B", "by": "FUND", "symbol": "DEMO", "qty": 10, "price": "100.00"}}]""");
        snapshots.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        List<String> tradeIds = new ArrayList<>();
        for (FixClient client : incremental) {
            Message traded = client.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
            Group trade = null;
            for (int i = 1; i <= traded.getGroupCount(268); i++) {
                if (traded.getGroup(i, 268).getChar(269) == '2') trade = traded.getGroup(i, 268);
            }
            assertNotNull(trade, traded.toString());
            assertEquals('0', trade.getChar(279));
            tradeIds.add(trade.getString(278));
        }
        assertEquals(List.of("T1", "T1"), tradeIds, "the trade's id is its MDEntryID");

        // A subscriber that arrives after the trade was never sent it.
        FixClient late = connect("LATE");
        Message lateRequest = marketDataRequest("L", '1', 0, "2B");
        lateRequest.setInt(265, 1);
        late.send(lateRequest);
        late.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);

        post("/steps", "{\"bust\": 1}");
        Message lateUpdate = late.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
        for (int i = 1; i <= lateUpdate.getGroupCount(268); i++) {
            assertEquals('B', lateUpdate.getGroup(i, 268).getChar(269), "only the volume changes for it: " + lateUpdate);
        }
        // Full refresh: the corrected volume only (no volume entry once nothing has traded).
        Message corrected = snapshots.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertEquals(0, corrected.getInt(268), corrected.toString());
        for (FixClient client : incremental) {
            Message busted = client.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
            Map<Character, Group> byType = new java.util.HashMap<>();
            for (int i = 1; i <= busted.getGroupCount(268); i++) byType.put(busted.getGroup(i, 268).getChar(269), busted.getGroup(i, 268));
            Group withdrawn = byType.get('2');
            assertNotNull(withdrawn, busted.toString());
            assertEquals('2', withdrawn.getChar(279), "deleted");
            assertEquals("T1", withdrawn.getString(278));
            assertEquals('0', withdrawn.getChar(285), "DeleteReason: cancellation / trade bust");
            if (client == incremental.get(0)) assertEquals('2', byType.get('B').getChar(279), "the volume entry goes too");
        }
    }

    @Test
    void aSecurityListRequestListsTheInstruments() throws Exception {
        FixClient client = connect("REFDATA");
        Message all = new quickfix.fix44.SecurityListRequest();
        all.setString(320, "ALL");
        all.setInt(559, 4);
        client.send(all);
        Message list = client.next(MsgType.SECURITY_LIST);   // arrives only if valid FIX 4.4
        assertEquals("ALL", list.getString(320));
        assertEquals("SL-ALL", list.getString(322), "the same response ID on every run");
        assertEquals(0, list.getInt(560));
        assertEquals(2, list.getInt(393));
        assertTrue(list.getBoolean(893), "LastFragment");
        Group demo = list.getGroup(1, 146);
        assertEquals("DEMO", demo.getString(55));
        assertEquals("tick 0.01", demo.getString(58));
        assertEquals("VOLA", list.getGroup(2, 146).getString(55));

        Message one = new quickfix.fix44.SecurityListRequest();
        one.setString(320, "ONE");
        one.setInt(559, 0);
        one.setString(55, "VOLA");
        client.send(one);
        Message vola = client.next(MsgType.SECURITY_LIST);
        assertEquals(1, vola.getGroupCount(146));
        assertEquals("1", vola.getGroup(1, 146).getString(561), "RoundLot is the lot size unless a round lot is set");

        Message unknown = new quickfix.fix44.SecurityListRequest();
        unknown.setString(320, "NOPE");
        unknown.setInt(559, 0);
        unknown.setString(55, "NOPE");
        client.send(unknown);
        Message none = client.next(MsgType.SECURITY_LIST);
        assertEquals(2, none.getInt(560), "no instruments found");
        assertEquals(0, none.getInt(393));
        assertFalse(none.hasGroup(146));

        Message dollars = new quickfix.fix44.SecurityListRequest();
        dollars.setString(320, "USD");
        dollars.setInt(559, 4);
        dollars.setString(15, "USD");
        client.send(dollars);
        Message usd = client.next(MsgType.SECURITY_LIST);
        assertEquals(1, usd.getInt(393), "only the instruments in Currency (15)");
        assertEquals("DEMO", usd.getGroup(1, 146).getString(55));
        Message yen = new quickfix.fix44.SecurityListRequest();
        yen.setString(320, "JPY");
        yen.setInt(559, 4);
        yen.setString(15, "JPY");
        client.send(yen);
        Message noYen = client.next(MsgType.SECURITY_LIST);
        assertEquals(2, noYen.getInt(560), "no instruments in that currency");
        assertEquals(0, noYen.getInt(393));

        Message subscribe = new quickfix.fix44.SecurityListRequest();
        subscribe.setString(320, "SUB");
        subscribe.setInt(559, 4);
        subscribe.setChar(263, '1');
        client.send(subscribe);
        Message refused = client.next(MsgType.SECURITY_LIST);
        assertEquals(1, refused.getInt(560), "invalid or unsupported request");
        assertEquals(0, refused.getInt(393));

        // FIX 4.2 has no SecurityList: the request is rejected at the session level.
        FixClient old = new FixClient("REFDATA-42", live.fixPort(), "FIX.4.2");
        clients.add(old);
        Message request = new quickfix.fix44.SecurityListRequest();
        request.setString(320, "OLD");
        request.setInt(559, 4);
        old.send(request);
        long until = System.currentTimeMillis() + 5000;
        while (!old.admin.contains("in 3") && System.currentTimeMillis() < until) Thread.sleep(20);
        assertTrue(old.admin.contains("in 3"), "session Reject: " + old.admin);
    }

    private static Message midpointPeg(String clOrdId, char side, long qty) {
        Message order = handled(newOrder(clOrdId, side, qty, "1"));
        order.removeField(44);
        order.setChar(40, 'P');
        order.setString(18, "M");
        return order;
    }

    @Test
    void aHiddenOrderOverFix44And42() throws Exception {
        post("/steps", """
            [{"sell": {"id": "S", "by": "MM", "symbol": "DEMO", "qty": 30, "price": "100.10"}},
             {"buy": {"id": "B", "by": "MM", "symbol": "DEMO", "qty": 30, "price": "100.00"}}]""");
        List<FixClient> hidden = new ArrayList<>();
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("HIDE-" + version, live.fixPort(), version);
            clients.add(client);
            hidden.add(client);
            Message order = handled(newOrder("H1", '1', 10, "100.05"));
            order.setString(18, "N");
            client.send(order);
            Message ack = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('0', ack.getChar(150));
            assertEquals("N", ack.getString(18), version + ": ExecInst echoed");
            // N with M: a midpoint peg is not displayed anyway; the report says M.
            Message peg = midpointPeg("H2", '1', 10);
            peg.setString(18, "M N");
            peg.setString(44, "99.00"); // at its limit, out of the way
            client.send(peg);
            Message pegAck = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('0', pegAck.getChar(150), pegAck.toString());
            assertEquals("M", pegAck.getString(18));
            Message iceberg = handled(newOrder("H3", '1', 10, "100.05"));
            iceberg.setString(18, "N");
            iceberg.setString(111, "5");
            client.send(iceberg);
            assertEquals("INVALID_DISPLAY_QTY: A hidden order displays nothing: it takes no display quantity",
                client.next(MsgType.EXECUTION_REPORT).getString(58));
        }
        JsonNode book = get("/book/DEMO");
        assertFalse(book.toString().contains("100.05"), book.toString());
        // An incoming sell reaches the hidden bids before the displayed one, in time order.
        post("/steps", "{\"sell\": {\"id\": \"S2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 15, \"price\": \"100.00\"}}");
        Message first = hidden.get(0).next(MsgType.EXECUTION_REPORT);
        assertEquals("100.05", first.getString(31));
        assertEquals("H1", first.getString(11));
        assertEquals(10, first.getInt(32));
        assertEquals("N", first.getString(18));
        Message second = hidden.get(1).next(MsgType.EXECUTION_REPORT);
        assertEquals("H1", second.getString(11));
        assertEquals(5, second.getInt(32));
        // ExecInst may be restated on a replace, not dropped.
        Message restated = handled(replace("H1", "H1b", "10", "100.04"));
        restated.setString(18, "N");
        hidden.get(1).send(restated);
        assertEquals('5', hidden.get(1).next(MsgType.EXECUTION_REPORT).getChar(150));
        Message shown = handled(replace("H1b", "H1c", "10", "100.04"));
        shown.setString(18, "6");
        hidden.get(1).send(shown);
        assertEquals("ExecInst(18) cannot be changed by a replace", hidden.get(1).next(MsgType.ORDER_CANCEL_REJECT).getString(58));
    }

    @Test
    void aMidpointPegOverFix44And42() throws Exception {
        post("/steps", """
            [{"sell": {"id": "S", "by": "MM", "symbol": "DEMO", "qty": 30, "price": "100.10"}},
             {"buy": {"id": "B", "by": "MM", "symbol": "DEMO", "qty": 30, "price": "100.00"}}]""");
        List<FixClient> pegs = new ArrayList<>();
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("PEG-" + version, live.fixPort(), version);
            clients.add(client);
            pegs.add(client);
            client.send(midpointPeg("M1", '1', version.equals("FIX.4.4") ? 20 : 10));
            Message ack = client.next(MsgType.EXECUTION_REPORT);       // arrives only if valid for the version
            assertEquals('0', ack.getChar(150));
            assertEquals('P', ack.getChar(40));
            assertEquals("M", ack.getString(18), version + ": ExecInst echoed");
            assertFalse(ack.isSetField(44), "no limit");
            if (version.equals("FIX.4.4")) assertEquals("100.05", ack.getString(839), "pegged at the midpoint");
            else assertFalse(ack.isSetField(839), "FIX 4.2 has no PeggedPrice");

            Message primary = midpointPeg("M2", '1', 10);
            primary.removeField(18);
            client.send(primary);
            assertTrue(client.next(MsgType.EXECUTION_REPORT).getString(58).startsWith("OrdType(40) P (pegged) needs ExecInst(18) M"));
            Message limit = handled(newOrder("M3", '1', 10, "100.00"));
            limit.setString(18, "M");
            client.send(limit);
            assertEquals("ExecInst(18) M (mid-price peg) needs OrdType(40) P (pegged)",
                client.next(MsgType.EXECUTION_REPORT).getString(58));
            Message offset = midpointPeg("M4", '1', 10);
            offset.setString(211, "0.01");
            client.send(offset);
            assertTrue(client.next(MsgType.EXECUTION_REPORT).getString(58).startsWith("Peg instruction field 211 is not supported"));
        }
        FixClient fix44 = pegs.get(0);
        FixClient fix42 = pegs.get(1);
        // A sell peg meets the earlier buy peg at the midpoint; the displayed book never showed either.
        FixClient dark = connect("DARK");
        dark.send(midpointPeg("D1", '2', 10));
        dark.next(MsgType.EXECUTION_REPORT);
        assertEquals("100.05", dark.next(MsgType.EXECUTION_REPORT).getString(31));
        Message filled = fix44.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', filled.getChar(150));
        assertEquals("100.05", filled.getString(31));
        JsonNode book = get("/book/DEMO");
        assertFalse(book.toString().contains("100.05"), book.toString());

        // The bid moves up: both pegs follow the midpoint, to a price between ticks.
        post("/steps", "{\"buy\": {\"id\": \"B2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.01\"}}");
        Message repriced = fix44.next(MsgType.EXECUTION_REPORT);
        assertEquals('D', repriced.getChar(150));
        assertEquals(3, repriced.getInt(378));
        assertEquals("100.055", repriced.getString(839));
        assertEquals("REPRICED 100.05 -> 100.055 (midpoint peg)", repriced.getString(58));
        Message repriced42 = fix42.next(MsgType.EXECUTION_REPORT);
        assertEquals('D', repriced42.getChar(150));
        assertEquals("REPRICED 100.05 -> 100.055 (midpoint peg)", repriced42.getString(58));

        // A replace sets a limit; ExecInst may be restated, not changed.
        Message withLimit = replace("M1", "M1b", "20", "100.02");
        withLimit.setChar(40, 'P');
        withLimit.setString(18, "M");
        fix44.send(withLimit);
        Message replaced = fix44.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150));
        assertEquals("100.02", replaced.getString(44));
        assertEquals("100.02", replaced.getString(839), "its limit is below the midpoint");
        Message toPostOnly = replace("M1b", "M1c", "20", "100.02");
        toPostOnly.setChar(40, 'P');
        toPostOnly.setString(18, "6");
        fix44.send(toPostOnly);
        assertEquals("ExecInst(18) cannot be changed by a replace", fix44.next(MsgType.ORDER_CANCEL_REJECT).getString(58));
    }

    @Test
    void aPostOnlyOrderOverFix44And42() throws Exception {
        post("/clock", "{\"to\": \"09:31:00\"}");
        post("/steps", "{\"sell\": {\"id\": \"S\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 30, \"price\": \"100.10\"}}");
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("POST-" + version, live.fixPort(), version);
            clients.add(client);
            Message order = handled(newOrder("P1", '1', 50, "100.09"));
            order.setString(18, "6");
            client.send(order);
            Message ack = client.next(MsgType.EXECUTION_REPORT);       // arrives only if valid for the version
            assertEquals('0', ack.getChar(150));
            assertEquals("6", ack.getString(18), version + ": ExecInst echoed");

            Message crossing = handled(newOrder("P2", '1', 50, "100.10"));
            crossing.setString(18, "6");
            client.send(crossing);
            Message rejected = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', rejected.getChar(150));
            assertTrue(rejected.getString(58).startsWith("WOULD_TAKE_LIQUIDITY"), rejected.getString(58));

            Message other = handled(newOrder("P3", '1', 50, "100.00"));
            other.setString(18, "6 G");
            client.send(other);
            assertEquals("ExecInst(18) G is not supported; only 6 (post-only), M (mid-price peg) and N (non-displayed)",
                client.next(MsgType.EXECUTION_REPORT).getString(58));
        }
        // A replace may restate ExecInst or leave it out, but not change it.
        FixClient client = clients.get(clients.size() - 2); // the FIX 4.4 session
        Message plain = newOrder("N1", '1', 10, "99.00");
        client.send(plain);
        client.next(MsgType.EXECUTION_REPORT);
        Message toPostOnly = replace("N1", "N2", "10", "99.01");
        toPostOnly.setString(18, "6");
        client.send(toPostOnly);
        assertEquals("ExecInst(18) cannot be changed by a replace", client.next(MsgType.ORDER_CANCEL_REJECT).getString(58));
        Message other = replace("P1", "P1-r", "50", "100.08");
        other.setString(18, "G");
        client.send(other);
        assertTrue(client.next(MsgType.ORDER_CANCEL_REJECT).getString(58).contains("ExecInst(18) G is not supported"));
        Message restated = replace("P1", "P1-s", "50", "100.08");
        restated.setString(18, "6");
        client.send(restated);
        Message replaced = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('5', replaced.getChar(150));
        assertEquals("6", replaced.getString(18));
        client.send(replace("P1-s", "P1-t", "50", "100.07"));      // left out: unchanged
        assertEquals("6", client.next(MsgType.EXECUTION_REPORT).getString(18));

        JsonNode p1 = get("/orders/POST-FIX.4.4/P1-t");
        assertTrue(p1.toString().contains("\"postOnly\":true"), p1.toString());
    }

    @Test
    void shortSalesAreMarkedAndRepricedOverFix44And42() throws Exception {
        post("/clock", "{\"to\": \"09:31:00\"}");
        post("/steps", "{\"restrictShortSales\": \"DEMO\"}");
        assertTrue(get("/state").path("symbols").path("DEMO").path("shortSaleRestricted").asBoolean(), get("/state").toString());
        post("/steps", "{\"buy\": {\"id\": \"B\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 100, \"price\": \"100.00\"}}");
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("SHORT-" + version, live.fixPort(), version);
            clients.add(client);
            Message order = handled(newOrder("S1", '5', 10, "99.90"));
            client.send(order);
            Message ack = client.next(MsgType.EXECUTION_REPORT);       // arrives only if valid for the version
            assertEquals('0', ack.getChar(150));
            assertEquals('5', ack.getChar(54), version + ": Side 5 echoed");
            Message repriced = client.next(MsgType.EXECUTION_REPORT);
            assertEquals("100.01", repriced.getString(44), version + ": one tick above the bid");
            assertTrue(repriced.getString(58).startsWith("REPRICED 99.90 -> 100.01"), repriced.getString(58));
            if (version.equals("FIX.4.4")) {
                assertEquals('D', repriced.getChar(150));
                assertEquals(3, repriced.getInt(378), "repricing of order");
            }

            Message exempt = handled(newOrder("S2", '6', 10, "100.00"));
            client.send(exempt);
            assertEquals('6', client.next(MsgType.EXECUTION_REPORT).getChar(54));
            Message fill = client.next(MsgType.EXECUTION_REPORT);
            assertEquals("100.00", fill.getString(31), version + ": exempt short sales trade at the bid");

            Message market = handled(newOrder("S3", '5', 10, "100.00"));
            market.setChar(40, '1');
            market.removeField(44);
            client.send(market);
            Message rejected = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', rejected.getChar(150));
            assertEquals('5', rejected.getChar(54), version + ": the reject echoes Side 5");
            assertTrue(rejected.getString(58).startsWith("SHORT_SALE_PRICE_TEST"), rejected.getString(58));

            client.send(handled(newOrder("S4", '7', 10, "100.00")));
            assertTrue(client.next(MsgType.EXECUTION_REPORT).getString(58).startsWith("Side(54) must be 1 (buy), 2 (sell), 5"));
        }
    }

    @Test
    void theTradingSessionStatusFollowsTheScheduleOverFix44And42() throws Exception {
        List<FixClient> sessions = new ArrayList<>();
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("SESSION-" + version, live.fixPort(), version);
            clients.add(client);
            sessions.add(client);
            Message subscribe = new quickfix.fix44.TradingSessionStatusRequest();
            subscribe.setString(335, "TS1");
            subscribe.setChar(263, '1');
            client.send(subscribe);
            Message open = client.next(MsgType.TRADING_SESSION_STATUS);   // arrives only if valid for the version
            assertEquals("TS1", open.getString(335));
            assertEquals("1", open.getString(336));
            assertEquals(2, open.getInt(340), version + ": open (the test starts at 09:31)");
            assertTrue(open.isSetField(344), version + ": today's close time");

            Message other = new quickfix.fix44.TradingSessionStatusRequest();
            other.setString(335, "TS2");
            other.setString(336, "AFTERHOURS");
            other.setChar(263, '0');
            client.send(other);
            if (version.equals("FIX.4.4")) {
                Message rejected = client.next(MsgType.TRADING_SESSION_STATUS);
                assertEquals(6, rejected.getInt(340), "request rejected");
                assertEquals(1, rejected.getInt(567), "unknown or invalid TradingSessionID");
            } else {
                Message rejected = client.next(MsgType.BUSINESS_MESSAGE_REJECT);
                assertTrue(rejected.getString(58).contains("Unknown TradingSessionID AFTERHOURS"), rejected.getString(58));
            }
        }
        post("/clock", "{\"to\": \"16:01:00\"}");
        for (FixClient client : sessions) assertEquals(5, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340), "pre-close");
        post("/clock", "{\"to\": \"16:06:00\"}");
        for (FixClient client : sessions) assertEquals(3, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340), "closed");
        post("/steps", "{\"nextDay\": true}");
        for (FixClient client : sessions) {
            Message preOpen = client.next(MsgType.TRADING_SESSION_STATUS);
            assertEquals(4, preOpen.getInt(340), "the next day starts in the opening call");
            assertTrue(preOpen.getString(58).endsWith("day 2"), preOpen.getString(58));
        }
    }

    private static Message subscribeSession(FixClient client, String reqId) throws Exception {
        Message subscribe = new quickfix.fix44.TradingSessionStatusRequest();
        subscribe.setString(335, reqId);
        subscribe.setChar(263, '1');
        client.send(subscribe);
        return client.next(MsgType.TRADING_SESSION_STATUS);
    }

    @Test
    void theSessionStatusIsSentOnceEachTimeAndAfterTheClosingAuction() throws Exception {
        FixClient client = connect("SESSION-ONCE");
        assertEquals(2, subscribeSession(client, "TS1").getInt(340));
        client.send(newOrder("B1", '1', 10, "99.00"));
        assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));

        post("/steps", """
            [{"halt": "DEMO"}, {"halt": "VOLA"}]""");
        post("/clock", "{\"to\": \"16:01:00\"}");
        assertEquals(5, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340),
            "pre-close on time, although every instrument is halted");
        FixClient late = connect("SESSION-LATE");
        assertEquals(5, subscribeSession(late, "TS2").getInt(340));
        late.send(newOrder("L1", '1', 10, "98.00"));
        late.next(MsgType.EXECUTION_REPORT);   // and no second status

        post("/steps", """
            [{"resume": "DEMO"}, {"resume": "VOLA"},
             {"sell": {"id": "S", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "99.00"}}]""");
        post("/clock", "{\"to\": \"16:06:00\"}");
        Message fill = client.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150), "the closing auction's fill comes before closed");
        assertEquals(3, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340));
        assertEquals('C', late.next(MsgType.EXECUTION_REPORT).getChar(150), "the day order expires at the close");
        assertEquals(3, late.next(MsgType.TRADING_SESSION_STATUS).getInt(340));
    }

    @Test
    void aVenueStartedAfterTheOpenSendsOneStatusThatStartsByTheOpen() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(10, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient client = new FixClient("FRESH", started.fixPort(), "FIX.4.4");
            clients.add(client);
            Message open = subscribeSession(client, "TS1");
            assertEquals(2, open.getInt(340));
            client.send(newOrder("F1", '1', 10, "99.00"));
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150), "no second status before the ack");
            assertEquals(open.getString(342), open.getString(341), "the session started by the open, not at 10:00");
        } finally {
            started.close();
        }
    }

    @Test
    void aMarketWideHaltReachesSessionAndSecurityStatusSubscribers() throws Exception {
        FixClient client = connect("MWCB");
        assertEquals(2, subscribeSession(client, "TS1").getInt(340));
        client.send(securityStatusRequest("S1", "DEMO", '1'));
        assertEquals(17, client.next(MsgType.SECURITY_STATUS).getInt(326));

        post("/steps", "{\"marketWideHalt\": 1}");
        Message halted = client.next(MsgType.SECURITY_STATUS);
        assertEquals(2, halted.getInt(326));
        assertEquals("Halted by the market-wide circuit breaker (Level 1): orders collect for a re-opening auction at 09:46:00",
            halted.getString(58));
        Message session = client.next(MsgType.TRADING_SESSION_STATUS);
        assertEquals(1, session.getInt(340), "the session is halted");
        assertTrue(session.getString(58).startsWith("Halted: market-wide circuit breaker Level 1 until 09:46:00, day 1"), session.getString(58));
        JsonNode state = get("/state");
        assertEquals(1, state.path("marketWideHalt").path("level").asInt(), state.toString());
        assertEquals("09:46:00", state.path("marketWideHalt").path("endsAt").asText(), state.toString());
        JsonNode refused = post("/steps", "{\"resume\": \"DEMO\"}");
        assertFalse(refused.path("ok").asBoolean(true), refused.toString());

        // Escalating changes no phase, but subscribers learn the new level.
        post("/clock", "{\"to\": \"09:35:00\"}");
        post("/steps", "{\"marketWideHalt\": 2}");
        Message level2 = client.next(MsgType.SECURITY_STATUS);
        assertEquals(2, level2.getInt(326));
        assertTrue(level2.getString(58).contains("(Level 2): orders collect for a re-opening auction at 09:50:00"), level2.getString(58));
        assertEquals(1, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340));

        post("/clock", "{\"to\": \"09:50:00\"}");
        assertEquals(3, client.next(MsgType.SECURITY_STATUS).getInt(326), "trading resumes");
        assertEquals(2, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340), "open again");
        assertTrue(get("/state").path("marketWideHalt").isMissingNode());

        post("/steps", "{\"marketWideHalt\": 3}");
        assertEquals("Halted by the market-wide circuit breaker (Level 3) for the rest of the day",
            client.next(MsgType.SECURITY_STATUS).getString(58));
        assertEquals(1, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340));
        post("/clock", "{\"to\": \"16:06:00\"}");
        assertEquals(18, client.next(MsgType.SECURITY_STATUS).getInt(326));
        assertTrue(get("/state").path("marketWideHalt").isMissingNode(), "a Level 3 halt ends with the close");
    }

    @Test
    void creditLimitRejectsAndTheKillSwitchReachTheClientOverFix() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(10, 0))
            .participant(limitforge.core.Participant.of("RISK").withRisk(new limitforge.core.RiskLimits(
                null, new java.math.BigDecimal("2000"), false, 0, null, java.util.Set.of())))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient client = new FixClient("RISK", started.fixPort(), "FIX.4.4");
            clients.add(client);
            client.send(newOrder("K1", '1', 10, "100.00"));
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            // 1000 open plus 1010 would exceed the 2000 credit limit: order exceeds limit.
            client.send(newOrder("K2", '1', 10, "101.00"));
            Message rejected = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', rejected.getChar(150));
            assertEquals(3, rejected.getInt(103));
            assertTrue(rejected.getString(58).startsWith("CREDIT_LIMIT: Exposure 2010.00"), rejected.getString(58));

            // The kill switch, through the HTTP API: the open order is cancelled, new orders rejected.
            post(started, "/steps", "{\"block\": {\"by\": \"RISK\", \"cancel\": true}}");
            Message cancelled = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('4', cancelled.getChar(150));
            assertEquals("KILL_SWITCH", cancelled.getString(58));
            JsonNode state = Json.JSON.readTree(http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + started.httpPort() + "/state")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("KILL_SWITCH", state.path("blocked").path("RISK").path("reason").asText(), state.toString());
            client.send(newOrder("K3", '1', 1, "100.00"));
            Message blocked = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', blocked.getChar(150));
            assertTrue(blocked.getString(58).startsWith("BLOCKED: Order entry is blocked for RISK"), blocked.getString(58));
        } finally {
            started.close();
        }
    }

    @Test
    void aCollaredMarketOrderIsCancelledAndAnAggressiveLimitOrderRejected() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(10, 0))
            .priceProtection(new limitforge.core.PriceProtection(
                new limitforge.core.PriceProtection.Band(new java.math.BigDecimal("5"), new java.math.BigDecimal("0.25")),
                new limitforge.core.PriceProtection.Band(new java.math.BigDecimal("2"), new java.math.BigDecimal("0.50"))))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient seller = new FixClient("PP-S", started.fixPort(), "FIX.4.4");
            FixClient buyer = new FixClient("PP-B", started.fixPort(), "FIX.4.4");
            clients.add(seller);
            clients.add(buyer);
            String[][] asks = {{"A1", "100.00"}, {"A2", "104.00"}, {"A3", "106.00"}};
            for (String[] ask : asks) {
                seller.send(newOrder(ask[0], '2', 10, ask[1]));
                assertEquals('0', seller.next(MsgType.EXECUTION_REPORT).getChar(150));
            }
            JsonNode state = Json.JSON.readTree(http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + started.httpPort() + "/state")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("5", state.path("priceProtection").path("marketCollar").path("percent").asText(), state.toString());

            // The collar is 105.00 (5% above the best offer 100.00): the 106.00 offer is out of reach.
            Message market = newOrder("M1", '1', 30, "100.00");
            market.setChar(40, '1');
            market.removeField(44);
            buyer.send(market);
            assertEquals('0', buyer.next(MsgType.EXECUTION_REPORT).getChar(150));
            assertEquals('F', buyer.next(MsgType.EXECUTION_REPORT).getChar(150));
            assertEquals('F', buyer.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message cancelled = buyer.next(MsgType.EXECUTION_REPORT);
            assertEquals('4', cancelled.getChar(150));
            assertEquals('4', cancelled.getChar(39));
            assertEquals(20, cancelled.getInt(14));
            assertEquals(0, cancelled.getInt(151));
            assertEquals("MARKET_COLLAR", cancelled.getString(58));

            // A buy more than 2% (2.12) above the best offer 106.00 is rejected.
            buyer.send(newOrder("L1", '1', 10, "109.00"));
            Message rejected = buyer.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', rejected.getChar(150));
            assertEquals(99, rejected.getInt(103));
            assertTrue(rejected.getString(58).startsWith("PRICE_PROTECTION: Buy price 109.00 is more than 2.12"),
                rejected.getString(58));
        } finally {
            started.close();
        }
    }

    @Test
    void lateOnCloseOrdersAndCancelsAreRejectedAsTooLate() throws Exception {
        ServerOptions options = new ServerOptions();
        java.time.Duration m10 = java.time.Duration.ofMinutes(10);
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(15, 45))
            .schedule(new limitforge.core.Schedule(java.time.LocalTime.of(9, 30), java.time.LocalTime.of(16, 0),
                java.time.LocalTime.of(16, 0)))
            .auctionCutoffs(new limitforge.core.AuctionCutoffs(null, null, null, java.time.Duration.ofMinutes(5), m10, m10))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient client = new FixClient("LATE", started.fixPort(), "FIX.4.4");
            FixClient old = new FixClient("LATE-42", started.fixPort(), "FIX.4.2");
            clients.add(client);
            clients.add(old);
            Message moc = newOrder("C1", '1', 10, "100.00");
            moc.setChar(40, '1');
            moc.removeField(44);
            moc.setChar(59, '7');
            client.send(moc);
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));

            post(started, "/clock", "{\"to\": \"15:50:00\"}");
            JsonNode state = Json.JSON.readTree(http.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + started.httpPort() + "/state")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body());
            assertEquals("15:55:00", state.path("cutoffs").path("marketOnClose").asText(), state.toString());
            assertEquals("15:50:00", state.path("cutoffs").path("cancelOnClose").asText(), state.toString());

            // A limit-on-close order (OrdType B, the FIX 4.2 way) after its cutoff: too late to enter.
            Message loc = newOrder("C2", '1', 10, "100.00");
            loc.setChar(40, 'B');
            loc.setChar(21, '1');
            old.send(loc);
            Message rejected = old.next(MsgType.EXECUTION_REPORT);  // arrives only if valid FIX 4.2
            assertEquals('8', rejected.getChar(150));
            assertEquals(4, rejected.getInt(103), "too late to enter");
            assertTrue(rejected.getString(58).startsWith("TOO_LATE: Limit-on-close orders are not accepted from 15:50:00"),
                rejected.getString(58));

            // The market-on-close order can no longer be cancelled: too late to cancel.
            quickfix.fix44.OrderCancelRequest cancel = new quickfix.fix44.OrderCancelRequest();
            cancel.setString(41, "C1");
            cancel.setString(11, "C1X");
            cancel.setString(55, "DEMO");
            cancel.setChar(54, '1');
            cancel.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
            client.send(cancel);
            Message refused = client.next(MsgType.ORDER_CANCEL_REJECT);
            assertEquals(0, refused.getInt(102), "too late to cancel");
            assertEquals('0', refused.getChar(39), "still new");
        } finally {
            started.close();
        }
    }

    @Test
    void extendedHoursOrdersTradeInThePreMarketSession() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(8, 0))
            .schedule(new limitforge.core.Schedule(java.time.LocalTime.of(9, 30), java.time.LocalTime.of(16, 0),
                java.time.LocalTime.of(16, 5), java.time.LocalTime.of(4, 0), java.time.LocalTime.of(20, 0)))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient client = new FixClient("EARLY", started.fixPort(), "FIX.4.4");
            FixClient old = new FixClient("EARLY-42", started.fixPort(), "FIX.4.2");
            clients.add(client);
            clients.add(old);
            Message session = subscribeSession(client, "TS1");
            assertEquals(2, session.getInt(340), "open, for extended-hours orders");
            assertEquals("1", session.getString(625), "pre-trading");
            assertTrue(session.getString(58).startsWith("Open: pre-market session"), session.getString(58));
            assertTrue(session.isSetField(345), "the post-market session's end");

            // TimeInForce 5 (GTX) is a DAY order eligible for extended hours; reports say so with TradingSessionID 6.
            Message gtx = newOrder("X1", '1', 100, "100.00");
            gtx.setChar(59, '5');
            client.send(gtx);
            Message ack = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('0', ack.getChar(150));
            assertEquals('0', ack.getChar(59));
            assertEquals("6", ack.getString(336));

            // A regular-hours order is accepted but waits for the opening auction: no trade, no TradingSessionID.
            client.send(newOrder("R1", '2', 100, "99.00"));
            Message regular = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('0', regular.getChar(150));
            assertFalse(regular.isSetField(336));

            // NYSE Pillar style: NoTradingSessions with TradingSessionID 6 (early, core and late), on FIX 4.2.
            Message pillar = newOrder("P1", '2', 40, "100.00");
            Group sessions = new Group(386, 336);
            sessions.setString(336, "6");
            pillar.addGroup(sessions);
            pillar.setChar(21, '1'); // HandlInst, required in FIX 4.2
            old.send(pillar);
            assertEquals("6", old.next(MsgType.EXECUTION_REPORT).getString(336)); // arrives only if valid FIX 4.2
            Message fill = old.next(MsgType.EXECUTION_REPORT);
            assertEquals('2', fill.getChar(39), "filled");
            assertEquals(40, fill.getInt(32));
            assertEquals('F', client.next(MsgType.EXECUTION_REPORT).getChar(150), "X1 trades with P1, not with R1");

            // Only 2 (core) and 6 are supported: the venue has one pre-market and one post-market session.
            Message early = newOrder("E1", '1', 10, "99.00");
            Group earlyOnly = new Group(386, 336);
            earlyOnly.setString(336, "1");
            early.addGroup(earlyOnly);
            client.send(early);
            Message rejected = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('8', rejected.getChar(150));
            assertTrue(rejected.getString(58).startsWith("TradingSessionID(336) must be 2 (core) or 6"), rejected.getString(58));

            // Eligibility cannot be changed by a replace.
            quickfix.fix44.OrderCancelReplaceRequest replace = new quickfix.fix44.OrderCancelReplaceRequest();
            replace.setString(41, "R1");
            replace.setString(11, "R1A");
            replace.setString(55, "DEMO");
            replace.setChar(54, '2');
            replace.setChar(40, '2');
            replace.setString(38, "100");
            replace.setString(44, "99.00");
            replace.setChar(59, '5');
            replace.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
            client.send(replace);
            Message refused = client.next(MsgType.ORDER_CANCEL_REJECT);
            assertTrue(refused.getString(58).contains("cannot be changed by a replace"), refused.getString(58));
        } finally {
            started.close();
        }
    }

    @Test
    void securityStatusCarriesTheLimitUpLimitDownBands() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0).withLuld(1))
            .startTime(java.time.LocalTime.of(10, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        LiveVenue started = LiveVenue.start(options);
        try {
            FixClient client = new FixClient("BANDS", started.fixPort(), "FIX.4.4");
            FixClient old = new FixClient("BANDS-42", started.fixPort(), "FIX.4.2");
            clients.add(client);
            clients.add(old);
            client.send(securityStatusRequest("B1", "DEMO", '1'));
            Message now = client.next(MsgType.SECURITY_STATUS);
            assertEquals(17, now.getInt(326));
            assertEquals(0, new BigDecimal("105.00").compareTo(now.getDecimal(332)), "HighPx is the upper band");
            assertEquals(0, new BigDecimal("95.00").compareTo(now.getDecimal(333)), "LowPx is the lower band");
            assertTrue(now.getString(58).contains("price band 95.00 - 105.00"), now.getString(58));
            old.send(securityStatusRequest("O1", "DEMO", '0'));
            Message oldNow = old.next(MsgType.SECURITY_STATUS);         // arrives only if valid FIX 4.2
            assertEquals(0, new BigDecimal("105.00").compareTo(oldNow.getDecimal(332)));

            // A sell through the lower band rests at it: the best offer is at the band, a limit down.
            client.send(newOrder("U1", '2', 10, "90.00"));
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message moved = client.next(MsgType.EXECUTION_REPORT);
            assertEquals(0, new BigDecimal("95.00").compareTo(moved.getDecimal(44)), "re-priced to the band: " + moved);
            assertEquals("REPRICED 90.00 -> 95.00 (price band; own limit 90.00)", moved.getString(58));
            Message limitDown = client.next(MsgType.SECURITY_STATUS);
            assertTrue(limitDown.getString(58).endsWith("; limit down"), limitDown.getString(58));

            // 15 seconds later: a pause, without bands; the order works at its own limit in the auction.
            post(started, "/clock", "{\"to\": \"10:00:15\"}");
            Message paused = client.next(MsgType.SECURITY_STATUS);
            assertEquals(2, paused.getInt(326));
            assertFalse(paused.isSetField(332), "no bands in a pause");
            assertTrue(paused.getString(58).contains("at 10:05:15"), paused.getString(58));
            assertEquals('D', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            // The auction would price at 90.10, below the 90.25 collar: extended, and subscribers are told the new end.
            post(started, "/steps", "{\"buy\": {\"id\": \"Y\", \"by\": \"FUND\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"90.10\"}}");
            post(started, "/clock", "{\"to\": \"10:05:15\"}");
            Message extended = client.next(MsgType.SECURITY_STATUS);
            assertTrue(extended.getString(58).contains("at 10:10:15"), extended.getString(58));
            // Reopened at 90.10 (U1 filled): one status, already with the new bands around 90.10.
            post(started, "/clock", "{\"to\": \"10:10:15\"}");
            assertEquals('F', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message reopened = client.next(MsgType.SECURITY_STATUS);
            assertEquals(3, reopened.getInt(326));
            assertEquals(0, new BigDecimal("94.61").compareTo(reopened.getDecimal(332)), reopened.toString());
            assertEquals(0, new BigDecimal("85.60").compareTo(reopened.getDecimal(333)), reopened.toString());
            assertNull(client.inbox.poll(500, TimeUnit.MILLISECONDS), "no second status with the same bands");
        } finally {
            started.close();
        }
    }

    @Test
    void minQtyOnAnImmediateOrCancelOrderOverFix44And42() throws Exception {
        post("/clock", "{\"to\": \"09:31:00\"}");
        post("/steps", "{\"sell\": {\"id\": \"S\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 30, \"price\": \"100.10\"}}");
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            FixClient client = new FixClient("MIN-" + version, live.fixPort(), version);
            clients.add(client);
            Message order = handled(newOrder("M1", '1', 50, "100.10"));
            order.setChar(59, '3');
            order.setString(110, "40");
            client.send(order);
            Message ack = client.next(MsgType.EXECUTION_REPORT);       // arrives only if valid for the version
            assertEquals("40", ack.getString(110), version + ": MinQty echoed");
            Message cancelled = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('4', cancelled.getChar(150));
            assertEquals(0, cancelled.getInt(14));
            assertEquals("MIN_QTY_UNFILLED", cancelled.getString(58));

            Message fraction = handled(newOrder("M2", '1', 50, "100.10"));
            fraction.setChar(59, '3');
            fraction.setString(110, "4.5");
            client.send(fraction);
            assertEquals("MinQty(110) must be a whole number", client.next(MsgType.EXECUTION_REPORT).getString(58));
        }
        FixClient client = connect("MIN-FILL");
        Message order = newOrder("M3", '1', 50, "100.10");
        order.setChar(59, '3');
        order.setString(110, "20");
        client.send(order);
        client.next(MsgType.EXECUTION_REPORT);
        assertEquals(30, client.next(MsgType.EXECUTION_REPORT).getInt(32), "30 is enough");
        assertEquals("IOC_REMAINDER", client.next(MsgType.EXECUTION_REPORT).getString(58));
    }

    @Test
    void pendingStatesComeBeforeEachAnswerOverFix44And42() throws Exception {
        for (String version : List.of("FIX.4.4", "FIX.4.2")) {
            String who = "PEND-" + version;
            FixClient client = new FixClient(who, live.fixPort(), version);
            clients.add(client);
            post("/faults", "{\"by\": \"" + who + "\", \"pendingStates\": true}");

            client.send(handled(newOrder("P1", '1', 10, "99.00")));
            Message pendingNew = client.next(MsgType.EXECUTION_REPORT);      // arrives only if valid for the version
            assertEquals('A', pendingNew.getChar(150), version);
            assertEquals('A', pendingNew.getChar(39));
            assertEquals("10", pendingNew.getString(151));
            Message ack = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('0', ack.getChar(150));
            assertEquals(ack.getString(37), pendingNew.getString(37), "the same OrderID");

            // A rejected order: Pending New without an OrderID, then the reject.
            client.send(handled(newOrder("P1", '1', 10, "99.00")));
            Message pendingReject = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('A', pendingReject.getChar(150));
            assertEquals("NONE", pendingReject.getString(37));
            assertEquals('8', client.next(MsgType.EXECUTION_REPORT).getChar(150));

            // Replace: Pending Replace shows the order as it stands, with the new ClOrdID.
            client.send(handled(replace("P1", "P2", "20", "99.00")));
            Message pendingReplace = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('E', pendingReplace.getChar(150));
            assertEquals('E', pendingReplace.getChar(39));
            assertEquals("P2", pendingReplace.getString(11));
            assertEquals("P1", pendingReplace.getString(41));
            assertEquals("10", pendingReplace.getString(38), "the quantity before the replace");
            Message replaced = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('5', replaced.getChar(150));
            assertEquals("20", replaced.getString(38));

            // A replace the venue refuses: Pending Replace, then OrderCancelReject with the order's status.
            client.send(handled(replace("P2", "P3", "20", "99.005")));
            assertEquals('E', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message refused = client.next(MsgType.ORDER_CANCEL_REJECT);
            assertEquals('0', refused.getChar(39), "back to New");

            client.send(cancel("P2", "P4"));
            Message pendingCancel = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('6', pendingCancel.getChar(150));
            assertEquals('6', pendingCancel.getChar(39));
            assertEquals("20", pendingCancel.getString(151));
            assertEquals('4', client.next(MsgType.EXECUTION_REPORT).getChar(150));

            // Nothing is pending for an order that is already done.
            client.send(cancel("P2", "P5"));
            assertEquals("P5", client.next(MsgType.ORDER_CANCEL_REJECT).getString(11));

            // Pending New describes the order as sent: time in force, peak and expiry.
            Message gtd = handled(newOrder("P7", '1', 30, "98.00"));
            gtd.setChar(59, '6');
            gtd.setString(432, DAY_ONE.plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
            gtd.setString(111, "10");
            client.send(gtd);
            Message pendingGtd = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('A', pendingGtd.getChar(150));
            assertEquals('6', pendingGtd.getChar(59));
            assertEquals(gtd.getString(432), pendingGtd.getString(432));
            if (version.equals("FIX.4.4")) assertEquals("10", pendingGtd.getString(111));
            client.next(MsgType.EXECUTION_REPORT);
            Message onClose = handled(newOrder("P8", '1', 10, "98.00"));
            if (version.equals("FIX.4.4")) onClose.setChar(59, '7');
            else onClose.setChar(40, 'B'); // limit on close: FIX 4.2 has no TimeInForce 7
            client.send(onClose);
            Message pendingOnClose = client.next(MsgType.EXECUTION_REPORT);
            if (version.equals("FIX.4.4")) assertEquals('7', pendingOnClose.getChar(59));
            else assertEquals('B', pendingOnClose.getChar(40), "limit on close in FIX 4.2");
            client.next(MsgType.EXECUTION_REPORT);

            // Faults count answers, not pending reports: dropNext 1 still loses the ack.
            post("/faults", "{\"by\": \"" + who + "\", \"dropNext\": 1}");
            client.send(handled(newOrder("P9", '1', 10, "98.00")));
            assertEquals('A', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            client.send(handled(newOrder("P10", '1', 10, "98.00")));
            assertEquals('A', client.next(MsgType.EXECUTION_REPORT).getChar(150));
            Message next = client.next(MsgType.EXECUTION_REPORT);
            assertEquals("P10", next.getString(11), "P9's ack was the one lost");
            assertEquals('0', next.getChar(150));

            post("/faults", "{\"by\": \"" + who + "\", \"pendingStates\": false}");
            client.send(handled(newOrder("P6", '1', 10, "99.00")));
            assertEquals('0', client.next(MsgType.EXECUTION_REPORT).getChar(150), "off again");
        }
    }

    @Test
    void aSequenceGapIsFilledAndTheReportArrivesAgainAsAPossibleDuplicate() throws Exception {
        FixClient client = connect("GAPPY");
        assertEquals(400, status("POST", "/faults", "{\"by\": \"GAPPY\", \"gapNext\": 2147483647}"),
            "a gap that would overflow the sequence number is refused");
        post("/faults", "{\"by\": \"GAPPY\", \"gapNext\": 3}");
        client.send(newOrder("G1", '1', 10, "99.00"));
        List<Message> reports = new ArrayList<>();
        reports.add(client.next(MsgType.EXECUTION_REPORT));
        Message more;
        while ((more = client.inbox.poll(1, TimeUnit.SECONDS)) != null) reports.add(more);
        assertTrue(client.admin.contains("out 2"), "the client asked for a resend: " + client.admin);
        assertTrue(client.admin.contains("in 4 gap fill"), "the venue filled the gap: " + client.admin);
        java.util.Set<String> execIds = new java.util.HashSet<>();
        for (Message report : reports) execIds.add(report.getString(17));
        assertEquals(1, execIds.size(), "one report, possibly delivered twice: " + reports);
        if (reports.size() > 1) assertTrue(reports.get(1).getHeader().getBoolean(43), "the resend has PossDupFlag");

        // The session carries on normally; the fault was used up.
        client.send(newOrder("G2", '1', 10, "98.00"));
        assertEquals("G2", client.next(MsgType.EXECUTION_REPORT).getString(11));
        assertNull(client.inbox.poll(500, TimeUnit.MILLISECONDS));
    }

    @Test
    void aMassStatusRequestReportsEveryWorkingOrder() throws Exception {
        FixClient client = connect("RECON");
        client.send(newOrder("A", '1', 10, "99.00"));
        client.next(MsgType.EXECUTION_REPORT);
        client.send(newOrder("VOLA", "B", '2', 5, "101.00"));
        client.next(MsgType.EXECUTION_REPORT);
        client.send(newOrder("C", '2', 7, "101.00"));
        client.next(MsgType.EXECUTION_REPORT);
        client.send(newOrder("D", '1', 3, "98.00"));
        client.next(MsgType.EXECUTION_REPORT);
        client.send(cancel("D", "D-x"));
        client.next(MsgType.EXECUTION_REPORT);                       // D is done: not reported

        client.send(massStatusRequest("M1", '7', null, null));
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Message er = client.next(MsgType.EXECUTION_REPORT);
            assertEquals('I', er.getChar(150));
            assertEquals("M1", er.getString(584));
            assertEquals(3, er.getInt(911));
            assertEquals(i == 2, er.getBoolean(912), er.toString());
            all.add(er.getString(11) + " " + er.getString(55) + " " + er.getChar(39) + " " + er.getString(151));
        }
        assertEquals(List.of("A DEMO 0 10", "B VOLA 0 5", "C DEMO 0 7"), all, "working orders, in order of entry");

        client.send(massStatusRequest("M2", '1', "DEMO", '2'));
        Message onlyC = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("C", onlyC.getString(11));
        assertEquals(1, onlyC.getInt(911));
        assertTrue(onlyC.getBoolean(912));

        client.send(massStatusRequest("M3", '1', "VOLA", '1'));
        Message none = client.next(MsgType.EXECUTION_REPORT);
        assertEquals("NONE", none.getString(37));
        assertEquals(0, none.getInt(911));
        assertEquals("M3", none.getString(584));

        client.send(massStatusRequest("M4", '3', null, null));
        Message reject = client.next(MsgType.BUSINESS_MESSAGE_REJECT);
        assertEquals("AF", reject.getString(372));
        assertEquals("M4", reject.getString(379));
        assertEquals(0, reject.getInt(380), "other: a request type this venue does not support");
        client.send(massStatusRequest("M5", '1', "NOPE", null));
        assertEquals(2, client.next(MsgType.BUSINESS_MESSAGE_REJECT).getInt(380), "unknown security");
        client.send(massStatusRequest("M6", '1', null, null));
        assertEquals(5, client.next(MsgType.BUSINESS_MESSAGE_REJECT).getInt(380), "Symbol is required for 585=1");
    }

    private static Message massStatusRequest(String reqId, char type, String symbol, Character side) {
        Message request = new quickfix.fix44.OrderMassStatusRequest();
        request.setString(584, reqId);
        request.setChar(585, type);
        if (symbol != null) request.setString(55, symbol);
        if (side != null) request.setChar(54, side);
        return request;
    }

    @Test
    void subscribersGetTheCloseBeforeNextDayRollsOver() throws Exception {
        FixClient watcher = connect("WATCHER");
        watcher.send(marketDataRequest("MD1", '1', 1, "25B"));
        watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        java.time.LocalDate today = live.query(venue -> live.fix().tradeDate());
        assertTrue(post("/steps", """
            [{"at": "16:01:00"},
             {"buy": {"id": "B", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "100.00"}},
             {"sell": {"id": "S", "by": "ARB", "symbol": "DEMO", "qty": 10, "price": "100.00"}},
             {"nextDay": true}]""").get("ok").asBoolean());
        // The step's own close comes first: closing price and volume, in session 5 (closed), dated day 1.
        Message closed = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        Map<Character, Group> entries = new java.util.HashMap<>();
        for (int i = 1; i <= closed.getGroupCount(268); i++) {
            Group entry = closed.getGroup(i, 268);
            entries.put(entry.getChar(269), entry);
        }
        assertEquals("100.00", entries.get('5').getString(270), closed.toString());
        assertEquals("10", entries.get('B').getString(271), closed.toString());
        assertEquals("5", entries.get('5').getString(625), closed.toString());
        assertEquals(today, entries.get('2').getUtcDateOnly(272), "MDEntryDate is the trading day");
        // Then day 2, with fresh statistics.
        Message dayTwo = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        for (int i = 1; i <= dayTwo.getGroupCount(268); i++) {
            assertNotEquals('5', dayTwo.getGroup(i, 268).getChar(269), dayTwo.toString());
        }
    }

    @Test
    void theJournalReplaysNextDayWithATimeAndAFailedNextDay() throws Exception {
        assertTrue(post("/steps", """
            [{"buy": {"id": "G", "by": "MM", "symbol": "DEMO", "qty": 10, "price": "99.00", "tif": "GTD", "expire": "17:00:00"}},
             {"at": "18:00:00", "nextDay": true}]""").get("ok").asBoolean());
        // Day 2: VOLA's closing auction is priced outside its static range, so it is extended and
        // nextDay fails, after running the close.
        JsonNode stuck = post("/steps", """
            [{"at": "16:01:00"},
             {"buy": {"id": "VB", "by": "MM", "symbol": "VOLA", "qty": 10, "price": "106.00"}},
             {"sell": {"id": "VS", "by": "ARB", "symbol": "VOLA", "qty": 10, "price": "106.00"}},
             {"nextDay": true}]""");
        assertFalse(stuck.get("ok").asBoolean(), stuck.toString());
        assertTrue(stuck.get("error").asText().contains("has not closed"), stuck.toString());

        Scenario replay = ScenarioParser.parse(text("/journal"), null);
        ScenarioRunner.Result replayed = ScenarioRunner.run(replay);
        assertTrue(replayed.passed(), replayed.failures() + " " + replayed.error());
        List<String> liveEvents = live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList());
        assertEquals(liveEvents, replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList());
    }

    @Test
    void loweringTheAckDelayNeverReordersMessages() throws Exception {
        FixClient client = connect("SLOW");
        post("/faults", "{\"by\": \"SLOW\", \"ackDelayMs\": 800}");
        client.send(newOrder("D1", '1', 10, "99.00"));
        awaitOrder("SLOW", "D1", "NEW"); // D1 has been processed; its ack is queued behind the 800 ms delay
        post("/faults", "{\"by\": \"SLOW\", \"ackDelayMs\": 0}");
        client.send(newOrder("D2", '1', 10, "99.00"));
        assertEquals("D1", client.next(MsgType.EXECUTION_REPORT).getString(11));
        assertEquals("D2", client.next(MsgType.EXECUTION_REPORT).getString(11));
    }

    @Test
    void marketDataSnapshotsFollowTheBook() throws Exception {
        FixClient watcher = connect("WATCHER");
        watcher.send(marketDataRequest("MD1", '1', 2, "012A"));
        Message empty = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertEquals("MD1", empty.getString(262));
        assertEquals(0, empty.getInt(268), "empty book");

        post("/steps", """
            [{"sell": {"id": "S1", "by": "MM", "symbol": "DEMO", "qty": 100, "price": "100.10"}},
             {"sell": {"id": "S2", "by": "MM", "symbol": "DEMO", "qty": 50,  "price": "100.10"}},
             {"sell": {"id": "S3", "by": "MM", "symbol": "DEMO", "qty": 70,  "price": "100.20"}},
             {"sell": {"id": "S4", "by": "MM", "symbol": "DEMO", "qty": 10,  "price": "100.30"}}]""");
        Message book = null;
        // S4 is a third level, outside depth 2: it changes nothing this subscriber sees, so no update.
        for (int i = 0; i < 3; i++) book = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        List<String> offers = entries(book, '1');
        assertEquals(List.of("100.10x150/2", "100.20x70/1"), offers, "depth 2, aggregated, with order counts");

        post("/steps", "{\"buy\": {\"id\": \"B1\", \"by\": \"TAKER\", \"symbol\": \"DEMO\", \"qty\": 120, \"price\": \"100.10\"}}");
        Message afterTrade = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertEquals(List.of("100.10x100", "100.10x20"), entries(afterTrade, '2'), "both trades, once per command");
        assertEquals(List.of("100.10x30/1", "100.20x70/1"), entries(afterTrade, '1'));

        // Unchanged content is not re-sent; unsubscribe stops updates.
        post("/steps", "{\"buy\": {\"id\": \"X1\", \"by\": \"TAKER\", \"symbol\": \"DEMO\", \"qty\": 1, \"price\": \"99.00\"}}");
        assertEquals(List.of("99.00x1/1"), entries(watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH), '0'));
        post("/steps", "{\"failNext\": {\"by\": \"TAKER\", \"count\": 1}}");
        post("/steps", "{\"buy\": {\"id\": \"X2\", \"by\": \"TAKER\", \"symbol\": \"DEMO\", \"qty\": 1, \"price\": \"99.00\"}}");
        watcher.send(marketDataRequest("MD1", '2', 2, "0"));
        post("/steps", "{\"cancel\": {\"id\": \"X1\", \"by\": \"TAKER\"}}");
        assertTrue(watcher.inbox.poll(500, TimeUnit.MILLISECONDS) == null, "no update for a rejected order or after unsubscribing");

        // Imbalance during a halt.
        watcher.send(marketDataRequest("MD2", '1', 1, "A"));
        assertEquals(0, watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH).getInt(268));
        post("/steps", """
            [{"halt": "DEMO"},
             {"buy": {"id": "B2", "by": "TAKER", "symbol": "DEMO", "qty": 200, "price": "100.50"}}]""");
        // The halt alone leaves this subscription's content (no imbalance) unchanged, so nothing is sent for it.
        Message imbalance = watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        assertEquals(List.of("100.50x90"), entries(imbalance, 'A'), "indicative price and surplus");
        assertTrue(imbalance.getGroup(1, 268).getString(58).contains("paired 110, surplus BUY"));
        assertEquals("7", imbalance.getGroup(1, 268).getString(625), "halted: quiescent");
    }

    @Test
    void incrementalUpdatesRebuildTheSameBookAsFullRefreshes() throws Exception {
        FixClient full = connect("FULL");
        FixClient inc = connect("INC");
        full.send(marketDataRequest("F", '1', 3, "01245789B"));
        Message incremental = marketDataRequest("I", '1', 3, "01245789B");
        incremental.setInt(265, 1);
        inc.send(incremental);
        Map<String, String> fullBook = snapshot(full.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH));
        Map<String, String> incBook = snapshot(inc.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH));
        assertEquals(fullBook, incBook);

        java.util.Random random = new java.util.Random(7);
        StringBuilder steps = new StringBuilder("[");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            if (i > 0) steps.append(',');
            if (!ids.isEmpty() && random.nextInt(4) == 0) {
                steps.append("{\"cancel\": {\"id\": \"").append(ids.remove(random.nextInt(ids.size())))
                    .append("\", \"by\": \"R\"}}");
                continue;
            }
            String id = "R" + i;
            ids.add(id);
            String price = new BigDecimal("99.90").add(new BigDecimal(random.nextInt(21)).movePointLeft(2)).toPlainString();
            steps.append("{\"").append(random.nextBoolean() ? "buy" : "sell").append("\": {\"id\": \"").append(id)
                .append("\", \"by\": \"R\", \"symbol\": \"DEMO\", \"qty\": ").append(1 + random.nextInt(50))
                .append(", \"price\": \"").append(price).append("\"}}");
        }
        steps.append(']');
        // One command per order over HTTP would be slow; one /steps call still publishes after every step.
        assertTrue(post("/steps", steps.toString()).get("ok").asBoolean());

        int updates = 0;
        for (Message message; (message = full.inbox.poll(500, TimeUnit.MILLISECONDS)) != null; ) fullBook = snapshot(message);
        for (Message message; (message = inc.inbox.poll(500, TimeUnit.MILLISECONDS)) != null; updates++) {
            assertEquals(MsgType.MARKET_DATA_INCREMENTAL_REFRESH, message.getHeader().getString(MsgType.FIELD));
            apply(incBook, message);
        }
        assertTrue(updates > 50, "updates: " + updates);
        assertTrue(fullBook.keySet().stream().anyMatch(k -> k.startsWith("2")) || fullBook.containsKey("B"), fullBook.toString());
        fullBook.keySet().removeIf(k -> k.startsWith("2"));                  // trades are events, not state
        incBook.keySet().removeIf(k -> k.startsWith("2"));
        assertEquals(fullBook, incBook);
    }

    /** A subscriber's view: book levels keyed by side and price, other entries by type. */
    private static Map<String, String> snapshot(Message message) throws FieldNotFound {
        Map<String, String> book = new java.util.TreeMap<>();
        for (int i = 1; i <= message.getGroupCount(268); i++) {
            Group entry = message.getGroup(i, 268);
            book.put(key(entry), value(entry));
        }
        return book;
    }

    private static void apply(Map<String, String> book, Message message) throws FieldNotFound {
        for (int i = 1; i <= message.getGroupCount(268); i++) {
            Group entry = message.getGroup(i, 268);
            assertEquals("DEMO", entry.getString(55));
            char action = entry.getChar(279);
            String key = key(entry);
            if (action == '2') {
                assertNotNull(book.remove(key), "delete of an entry the client does not have: " + key);
            } else if (action == '1') {
                assertNotNull(book.put(key, value(entry)), "change of an entry the client does not have: " + key);
            } else if (entry.getChar(269) == '2') {
                book.put("2" + i + "@" + message.getHeader().getInt(34), value(entry));
            } else {
                assertNull(book.put(key, value(entry)), "new entry the client already has: " + key);
            }
        }
    }

    private static String key(Group entry) throws FieldNotFound {
        char type = entry.getChar(269);
        return type == '0' || type == '1' || type == '2' ? type + entry.getString(270) : String.valueOf(type);
    }

    private static String value(Group entry) throws FieldNotFound {
        return field(entry, 270) + "x" + field(entry, 271) + "/" + field(entry, 346);
    }

    private static String field(Group entry, int tag) throws FieldNotFound {
        return entry.isSetField(tag) ? entry.getString(tag) : "-";
    }

    @Test
    void unsupportedMarketDataRequestsAreRejected() throws Exception {
        FixClient client = connect("MDCLIENT");
        client.send(marketDataRequest("R1", '1', 0, "0"));
        client.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        client.send(marketDataRequest("R1", '1', 0, "0"));
        Message reject = client.next(MsgType.MARKET_DATA_REQUEST_REJECT);
        assertEquals("R1", reject.getString(262));
        assertEquals('1', reject.getChar(281), "duplicate MDReqID");

        Message unknown = marketDataRequest("R2", '1', 0, "0");
        unknown.getGroup(1, 146).setString(55, "NOPE");
        client.send(unknown);
        assertEquals('0', client.next(MsgType.MARKET_DATA_REQUEST_REJECT).getChar(281));

        client.send(marketDataRequest("R3", '1', 0, "6"));
        assertEquals('8', client.next(MsgType.MARKET_DATA_REQUEST_REJECT).getChar(281));
    }

    @Test
    void massQuotesAreAcknowledgedAsAWholeAndFillLikeOrders() throws Exception {
        FixClient mm = connect("QMM");
        FixClient taker = connect("QTAKER");
        mm.send(massQuote("Q1", 2, quoteEntry("E1", "DEMO", "99.90", 100, "100.10", 100),
            quoteEntry("E2", "NOPE", "1.00", 1, null, null)));
        Message ack = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        assertEquals("Q1", ack.getString(117));
        assertEquals(0, ack.getInt(297), "accepted, though one entry was rejected");
        Group set = ack.getGroup(1, 296);
        assertEquals("1", set.getString(302));
        assertEquals(2, set.getInt(304));
        assertEquals("E1", set.getGroup(1, 295).getString(299));
        assertFalse(set.getGroup(1, 295).isSetField(368));
        assertEquals("E2", set.getGroup(2, 295).getString(299));
        assertEquals(1, set.getGroup(2, 295).getInt(368), "unknown symbol");
        assertTrue(ack.getString(58).contains("Unknown symbol NOPE"), ack.getString(58));
        assertNull(mm.inbox.poll(300, TimeUnit.MILLISECONDS), "no ExecutionReport for placing a quote");

        // Quote sides fill like orders, with ClOrdID <QuoteID>:<QuoteEntryID>:<B|S>.
        taker.send(newOrder("T1", '2', 30, "99.90"));
        Message fill = mm.next(MsgType.EXECUTION_REPORT);
        assertEquals("Q1:1:E1:B", fill.getString(11));
        assertEquals('F', fill.getChar(150));
        assertEquals("30", fill.getString(32));
        assertEquals("70", fill.getString(151));

        // QuoteResponseLevel 1 with nothing wrong: no acknowledgement. Then a rejected entry is acknowledged alone.
        mm.send(massQuote("Q2", 1, quoteEntry("E1", "DEMO", "99.90", 50, "100.10", 100)));
        mm.send(massQuote("Q3", 1, quoteEntry("E1", "DEMO", "100.20", 10, "100.20", 10)));
        Message rejected = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        assertEquals("Q3", rejected.getString(117));
        assertEquals(5, rejected.getInt(297), "every entry rejected");
        assertEquals(7, rejected.getInt(300), "invalid bid/ask spread");
        assertEquals(7, rejected.getGroup(1, 296).getGroup(1, 295).getInt(368));
        // The crossed entry withdrew both quotes: nothing is left for QuoteCancel.
        assertEquals(0, post("/steps", "{\"expect\": {\"orders\": {\"QMM/Q2:1:E1:B\": \"CANCELLED\"}}}").get("failures").size());

        mm.send(massQuote("Q4", 0, quoteEntry("E1", "DEMO", "99.80", 20, "100.30", 20)));
        mm.send(quoteCancel("C1", 4));
        Message cancelled = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        assertEquals("C1", cancelled.getString(117));
        assertEquals(4, cancelled.getInt(297), "cancelled all");
        assertEquals("2 quote sides cancelled", cancelled.getString(58));
        assertNull(mm.inbox.poll(300, TimeUnit.MILLISECONDS), "no ExecutionReports for withdrawn quotes");

        // The journal replays the quotes exactly.
        ScenarioRunner.Result replayed = ScenarioRunner.run(ScenarioParser.parse(text("/journal"), null));
        assertNull(replayed.error(), replayed.error());
        assertEquals(live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList()),
            replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList());
    }

    @Test
    void quotesGoWithTheirSessionEvenWhenOrdersStay() throws Exception {
        live.close();
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(java.time.LocalTime.of(8, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        options.cancelOnDisconnect = false;
        live = LiveVenue.start(options);
        post("/clock", "{\"to\": \"09:31:00\"}");
        FixClient mm = connect("QMM");
        mm.send(newOrder("O1", '1', 10, "99.00"));
        mm.next(MsgType.EXECUTION_REPORT);
        mm.send(massQuote("Q1", 2, quoteEntry("E1", "DEMO", "99.90", 100, "100.10", 100)));
        mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        mm.close();
        awaitOrder("QMM", "Q1:1:E1:B", "CANCELLED");
        awaitOrder("QMM", "Q1:1:E1:S", "CANCELLED");
        assertEquals("NEW", awaitOrder("QMM", "O1", "NEW").get("status").asText(), "orders stay without cancel-on-disconnect");
        assertTrue(text("/journal").contains("CANCEL_ON_DISCONNECT"));
    }

    // Trade reconciliation: a TradeCaptureReportRequest replays the requester's fills, busts and
    // corrections in order, each correction or bust referring to the version before it.
    @Test
    void tradeCaptureReportsReplayFillsBustsAndCorrections() throws Exception {
        post("/steps", "{\"sell\": {\"id\": \"A1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.10\"}}");
        post("/steps", "{\"sell\": {\"id\": \"A2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 30, \"price\": \"100.20\"}}");
        FixClient client = connect("RECON");
        client.send(newOrder("R1", '1', 10, "100.10"));
        client.next(MsgType.EXECUTION_REPORT);
        Message fill1 = client.next(MsgType.EXECUTION_REPORT);
        client.send(newOrder("R2", '1', 10, "100.20"));
        client.next(MsgType.EXECUTION_REPORT);
        Message fill2 = client.next(MsgType.EXECUTION_REPORT);
        post("/steps", "{\"bust\": " + fill1.getString(527).substring(1) + "}");
        assertEquals('H', client.next(MsgType.EXECUTION_REPORT).getChar(150));
        post("/steps", "{\"correct\": {\"trade\": " + fill2.getString(527).substring(1) + ", \"price\": \"100.15\"}}");
        assertEquals('G', client.next(MsgType.EXECUTION_REPORT).getChar(150));

        client.send(tradeCaptureRequest("TC1", "1"));
        Message ack = client.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK);
        assertEquals("TC1", ack.getString(568));
        assertEquals(0, ack.getInt(749));
        assertEquals(0, ack.getInt(750), "accepted");
        assertEquals(4, ack.getInt(748));
        List<Message> reports = new ArrayList<>();
        for (int i = 0; i < 4; i++) reports.add(client.next(MsgType.TRADE_CAPTURE_REPORT));
        String date = DAY_ONE.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        for (int i = 0; i < 4; i++) {
            Message report = reports.get(i);
            assertEquals("TC1", report.getString(568));
            assertEquals(4, report.getInt(748));
            assertEquals(i == 3, report.getBoolean(912), "LastRptRequested on the last one");
            assertFalse(report.getBoolean(570));
            assertEquals(date, report.getString(75));
            assertEquals("DEMO", report.getString(55));
            Group side = report.getGroup(1, 552);
            assertEquals('1', side.getChar(54));
            assertEquals("RECON", side.getGroup(1, 453).getString(448));
        }
        Message trade1 = reports.get(0);
        assertEquals('0', trade1.getChar(487));
        assertEquals('0', trade1.getChar(856));
        assertEquals('F', trade1.getChar(150));
        assertEquals(fill1.getString(17), trade1.getString(17), "the fill's ExecID");
        assertEquals(fill1.getString(527), trade1.getString(880), "TrdMatchID as the fill's SecondaryExecID");
        assertEquals(fill1.getString(37), trade1.getGroup(1, 552).getString(37));
        assertEquals("R1", trade1.getGroup(1, 552).getString(11));
        assertEquals("10", trade1.getString(32));
        assertEquals("100.10", trade1.getString(31));
        assertFalse(trade1.isSetField(572));
        Message trade2 = reports.get(1);
        assertEquals(fill2.getString(17), trade2.getString(17));
        assertEquals("100.20", trade2.getString(31));
        Message bust = reports.get(2);
        assertEquals('1', bust.getChar(487));
        assertEquals('7', bust.getChar(856));
        assertEquals('H', bust.getChar(150));
        assertEquals(trade1.getString(571), bust.getString(572), "refers to the trade it cancels");
        assertEquals(fill1.getString(527), bust.getString(880));
        assertEquals("100.10", bust.getString(31));
        Message correction = reports.get(3);
        assertEquals('2', correction.getChar(487));
        assertEquals('5', correction.getChar(856));
        assertEquals('G', correction.getChar(150));
        assertEquals(trade2.getString(571), correction.getString(572));
        assertEquals("100.15", correction.getString(31));
        assertEquals("10", correction.getString(32));
        assertEquals(4, reports.stream().map(r -> {
            try {
                return r.getString(571);
            } catch (quickfix.FieldNotFound e) {
                throw new AssertionError(e);
            }
        }).distinct().count(), "TradeReportIDs are unique");

        // Filters: a fill's ExecID gives its whole history; ExecType G only corrections.
        Message byExecId = tradeCaptureRequest("TC2", "1");
        byExecId.setString(17, fill1.getString(17));
        client.send(byExecId);
        assertEquals(2, client.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK).getInt(748));
        assertEquals('F', client.next(MsgType.TRADE_CAPTURE_REPORT).getChar(150));
        assertEquals('H', client.next(MsgType.TRADE_CAPTURE_REPORT).getChar(150));
        Message corrections = tradeCaptureRequest("TC3", "0");
        corrections.setChar(150, 'G');
        client.send(corrections);
        assertEquals(1, client.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK).getInt(748));
        assertEquals(correction.getString(571), client.next(MsgType.TRADE_CAPTURE_REPORT).getString(571));

        // Nothing since tomorrow: completed with none.
        Message tomorrow = tradeCaptureRequest("TC4", "1");
        quickfix.fix44.TradeCaptureReportRequest.NoDates since = new quickfix.fix44.TradeCaptureReportRequest.NoDates();
        since.setString(75, DAY_ONE.plusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        tomorrow.addGroup(since);
        client.send(tomorrow);
        Message none = client.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK);
        assertEquals(1, none.getInt(750), "completed");
        assertEquals(0, none.getInt(748));
        assertNull(client.inbox.poll(300, TimeUnit.MILLISECONDS), "no reports");

        // Refused: unknown symbol (1), request type (8), subscriptions and filters not supported (99).
        Message unknown = tradeCaptureRequest("TC5", "1");
        unknown.setString(55, "NOPE");
        Message unmatched = tradeCaptureRequest("TC6", "2");
        Message subscribe = tradeCaptureRequest("TC7", "1");
        subscribe.setChar(263, '1');
        Message byTrdType = tradeCaptureRequest("TC8", "1");
        byTrdType.setInt(828, 0);
        int[] expected = {1, 8, 99, 99};
        Message[] requests = {unknown, unmatched, subscribe, byTrdType};
        for (int i = 0; i < requests.length; i++) {
            client.send(requests[i]);
            Message refused = client.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK);
            assertEquals(2, refused.getInt(750), "rejected");
            assertEquals(expected[i], refused.getInt(749), refused.getString(58));
        }
        assertNull(client.inbox.poll(300, TimeUnit.MILLISECONDS), "no reports");

        // A drop copy session sees the trades of the participants it covers: both sides here.
        FixClient risk = connect("RISK");
        risk.send(tradeCaptureRequest("TC9", "1"));
        assertEquals(8, risk.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK).getInt(748));
        java.util.Set<String> owners = new java.util.TreeSet<>();
        for (int i = 0; i < 8; i++) owners.add(risk.next(MsgType.TRADE_CAPTURE_REPORT).getGroup(1, 552).getGroup(1, 453).getString(448));
        assertEquals(java.util.Set.of("MM", "RECON"), owners);
        // DESK only covers TRADER1.
        FixClient desk = connect("DESK");
        desk.send(tradeCaptureRequest("TC10", "1"));
        assertEquals(0, desk.next(MsgType.TRADE_CAPTURE_REPORT_REQUEST_ACK).getInt(748));
    }

    private static Message tradeCaptureRequest(String reqId, String type) {
        quickfix.fix44.TradeCaptureReportRequest request = new quickfix.fix44.TradeCaptureReportRequest();
        request.setString(568, reqId);
        request.setString(569, type);
        return request;
    }

    // Market maker protection: the pulled quotes are reported, later quotes are refused (368=3), and a
    // MassQuote with MMProtectionReset (9773) Y quotes again.
    @Test
    void marketMakerProtectionPullsQuotesUntilAMassQuoteResetsIt() throws Exception {
        live.close();
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .participant(limitforge.core.Participant.of("QMM").withQuoteProtection(
                new limitforge.core.QuoteProtection(java.time.Duration.ofSeconds(1), 50, 0, 0)))
            .startTime(java.time.LocalTime.of(8, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        live = LiveVenue.start(options);
        post("/clock", "{\"to\": \"09:31:00\"}");
        FixClient mm = connect("QMM");
        FixClient taker = connect("QTAKER");
        // Wait for the acknowledgement: the taker's order on its own session could otherwise arrive first.
        mm.send(massQuote("Q1", 2, quoteEntry("E1", "DEMO", "99.90", 100, "100.10", 100)));
        assertEquals(0, mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT).getInt(297));
        taker.send(newOrder("T1", '2', 60, "99.90"));
        Message fill = mm.next(MsgType.EXECUTION_REPORT);
        assertEquals('F', fill.getChar(150));
        for (String clOrdId : List.of("Q1:1:E1:B", "Q1:1:E1:S")) {
            Message pulled = mm.next(MsgType.EXECUTION_REPORT);
            assertEquals(clOrdId, pulled.getString(11));
            assertEquals('4', pulled.getChar(150));
            assertEquals("QUOTE_PROTECTION", pulled.getString(58));
        }

        mm.send(massQuote("Q2", 1, quoteEntry("E1", "DEMO", "99.80", 100, "100.10", 100)));
        Message refused = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        assertEquals("Q2", refused.getString(117));
        assertEquals(5, refused.getInt(297));
        assertEquals(3, refused.getGroup(1, 296).getGroup(1, 295).getInt(368), "exceeds limit");
        assertTrue(refused.getString(58).contains("reset it to quote again"), refused.getString(58));

        Message reset = massQuote("Q3", 2, quoteEntry("E1", "DEMO", "99.80", 100, "100.10", 100));
        reset.setString(9773, "Y");
        mm.send(reset);
        Message accepted = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        assertEquals("Q3", accepted.getString(117));
        assertEquals(0, accepted.getInt(297));
        assertFalse(accepted.getGroup(1, 296).getGroup(1, 295).isSetField(368));
        assertEquals(0, post("/steps", "{\"expect\": {\"orders\": {\"QMM/Q3:1:E1:B\": \"NEW\"}}}").get("failures").size());

        ScenarioRunner.Result replayed = ScenarioRunner.run(ScenarioParser.parse(text("/journal"), null));
        assertNull(replayed.error(), replayed.error());
        assertEquals(live.query(venue -> venue.events().stream().map(GatewayEndToEndTest::comparable).toList()),
            replayed.venue().events().stream().map(GatewayEndToEndTest::comparable).toList());
    }

    // A quote side that trades on arrival and so trips the protection: the fill is still reported, and
    // the entry is refused (the offer side is never placed).
    @Test
    void aQuoteThatTripsProtectionOnArrivalStillReportsItsFill() throws Exception {
        live.close();
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .participant(limitforge.core.Participant.of("QMM").withQuoteProtection(
                new limitforge.core.QuoteProtection(java.time.Duration.ofSeconds(1), 50, 0, 0)))
            .startTime(java.time.LocalTime.of(8, 0))
            .build();
        options.date = DAY_ONE;
        options.fixPort = 0;
        options.httpPort = 0;
        live = LiveVenue.start(options);
        post("/clock", "{\"to\": \"09:31:00\"}");
        FixClient mm = connect("QMM");
        FixClient taker = connect("QTAKER");
        taker.send(newOrder("T1", '2', 60, "99.90"));
        assertEquals('0', taker.next(MsgType.EXECUTION_REPORT).getChar(150));
        mm.send(massQuote("Q1", 2, quoteEntry("E1", "DEMO", "99.90", 100, "100.10", 100)));
        List<String> seen = new ArrayList<>();
        Message m;
        while ((m = mm.inbox.poll(1000, TimeUnit.MILLISECONDS)) != null) {
            String type = m.getHeader().getString(35);
            seen.add(type.equals("8") ? "8 " + m.getString(11) + " 150=" + m.getChar(150) : type + " 297=" + m.getInt(297));
        }
        assertEquals(List.of("8 Q1:1:E1:B 150=F", "8 Q1:1:E1:B 150=4", "b 297=5"), seen.stream()
            .map(s -> s.startsWith("b") ? "b 297=" + s.substring(6) : s).toList(), seen.toString());
    }

    // Drop copies follow quote sides from placement to withdrawal, though the owner only gets acknowledgements.
    @Test
    void dropCopiesSeeQuotesPlacedAndWithdrawn() throws Exception {
        FixClient risk = connect("RISK");
        FixClient mm = connect("QMM");
        FixClient taker = connect("QTAKER");
        mm.send(massQuote("Q1", 2, quoteEntry("E1", "DEMO", "99.90", 100, "100.10", 100)));
        mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        taker.send(newOrder("T1", '2', 30, "99.90"));
        taker.next(MsgType.EXECUTION_REPORT);
        mm.next(MsgType.EXECUTION_REPORT);
        mm.send(quoteCancel("C1", 4));
        mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        List<String> seen = new ArrayList<>();
        Message m;
        while ((m = risk.inbox.poll(500, TimeUnit.MILLISECONDS)) != null) {
            seen.add(m.getHeader().getString(115) + " " + m.getString(11) + " 150=" + m.getChar(150) + " 39=" + m.getChar(39));
        }
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("QMM Q1:1:E1:B 150=0")), seen.toString());
    }

    // QuoteEntryID need only be unique within its quote set.
    @Test
    void quoteEntryIdsMayRepeatAcrossQuoteSets() throws Exception {
        FixClient mm = connect("QMM");
        quickfix.fix44.MassQuote quote = new quickfix.fix44.MassQuote();
        quote.setString(117, "Q1");
        quote.setInt(301, 2);
        String[][] sets = {{"S1", "DEMO", "99.90"}, {"S2", "VOLA", "99.50"}};
        for (String[] s : sets) {
            quickfix.fix44.MassQuote.NoQuoteSets set = new quickfix.fix44.MassQuote.NoQuoteSets();
            set.setString(302, s[0]);
            set.setInt(304, 1);
            set.addGroup(quoteEntry("1", s[1], s[2], 100, null, null));
            quote.addGroup(set);
        }
        mm.send(quote);
        Message ack = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        JsonNode result = post("/steps", "{\"expect\": {\"book\": {\"DEMO\": {\"bids\": [[\"99.90\", 100]]}, \"VOLA\": {\"bids\": [[\"99.50\", 100]]}}}}");
        assertEquals(0, result.get("failures").size(), result.toString());
    }

    // An entry without Symbol is rejected, journaled as symbol: null, and replays the same.
    @Test
    void aQuoteEntryWithoutSymbolIsRejectedAndReplays() throws Exception {
        FixClient mm = connect("QMM");
        quickfix.fix44.MassQuote.NoQuoteSets.NoQuoteEntries entry = new quickfix.fix44.MassQuote.NoQuoteSets.NoQuoteEntries();
        entry.setString(299, "E1");
        entry.setString(132, "99.90");
        entry.setString(134, "100");
        mm.send(massQuote("Q1", 2, entry));
        Message ack = mm.next(MsgType.MASS_QUOTE_ACKNOWLEDGEMENT);
        String journal = text("/journal");
        Scenario parsed = ScenarioParser.parse(journal, null);
        ScenarioRunner.Result replayed = ScenarioRunner.run(parsed);
        assertNull(replayed.error(), replayed.error());
    }

    // Moving both sides up moves the offer first, so the old offer is not withdrawn as a self-trade.
    @Test
    void movingBothSidesOfAQuoteSendsNoExecutionReports() throws Exception {
        FixClient mm = connect("QMM");
        mm.send(massQuote("Q1", 0, quoteEntry("E1", "DEMO", "99.90", 100, "100.00", 100)));
        mm.send(massQuote("Q2", 0, quoteEntry("E1", "DEMO", "100.05", 100, "100.15", 100)));
        Message m = mm.inbox.poll(500, TimeUnit.MILLISECONDS);
        assertNull(m);
    }

    private static Message massQuote(String quoteId, int responseLevel, Group... entries) {
        quickfix.fix44.MassQuote quote = new quickfix.fix44.MassQuote();
        quote.setString(117, quoteId);
        quote.setInt(301, responseLevel);
        quickfix.fix44.MassQuote.NoQuoteSets set = new quickfix.fix44.MassQuote.NoQuoteSets();
        set.setString(302, "1");
        set.setInt(304, entries.length);
        for (Group entry : entries) set.addGroup(entry);
        quote.addGroup(set);
        return quote;
    }

    private static Group quoteEntry(String id, String symbol, String bid, long bidSize, String offer, Long offerSize) {
        quickfix.fix44.MassQuote.NoQuoteSets.NoQuoteEntries entry = new quickfix.fix44.MassQuote.NoQuoteSets.NoQuoteEntries();
        entry.setString(299, id);
        entry.setString(55, symbol);
        entry.setString(132, bid);
        entry.setString(134, Long.toString(bidSize));
        if (offer != null) {
            entry.setString(133, offer);
            entry.setString(135, Long.toString(offerSize));
        }
        return entry;
    }

    private static Group quoteEntry(String id, String symbol, String bid, long bidSize, String offer, long offerSize) {
        return quoteEntry(id, symbol, bid, bidSize, offer, Long.valueOf(offerSize));
    }

    private static Message quoteCancel(String quoteId, int type, String... symbols) {
        quickfix.fix44.QuoteCancel cancel = new quickfix.fix44.QuoteCancel();
        cancel.setString(117, quoteId);
        cancel.setInt(298, type);
        for (String symbol : symbols) {
            quickfix.fix44.QuoteCancel.NoQuoteEntries entry = new quickfix.fix44.QuoteCancel.NoQuoteEntries();
            entry.setString(55, symbol);
            cancel.addGroup(entry);
        }
        return cancel;
    }

    @Test
    void anOrderByOrderBookShowsEachDisplayedOrderAndWhenItLosesItsPlace() throws Exception {
        FixClient watcher = connect("MBO");
        Message request = marketDataRequest("O", '1', 0, "01");
        request.setInt(265, 1);
        request.setBoolean(266, false); // AggregatedBook=N: order by order
        watcher.send(request);
        assertEquals(0, watcher.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH).getInt(268));

        post("/steps", "{\"buy\": {\"id\": \"B1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 100, \"price\": \"100.00\"}}");
        Group added = only(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH));
        String b1 = added.getString(278);
        assertEquals(b1, added.getString(37), "MDEntryID is the venue order id");
        assertEquals("0 0 100.00x100 @1", update(added), "a new bid, first in its queue");

        post("/steps", "{\"buy\": {\"id\": \"B2\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 50, \"price\": \"100.00\"}}");
        added = only(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH));
        String b2 = added.getString(278);
        assertEquals("0 0 100.00x50 @2", update(added), "behind B1");

        post("/steps", """
            [{"buy": {"id": "H", "by": "MM", "symbol": "DEMO", "qty": 30, "price": "100.00", "hidden": true}},
             {"sell": {"id": "S1", "by": "TAKER", "symbol": "DEMO", "qty": 40, "price": "100.00"}}]""");
        // The hidden order sends nothing; the fill shrinks B1, which keeps its place: a change.
        Group changed = only(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH));
        assertEquals("1 0 100.00x60", update(changed));
        assertEquals(b1, changed.getString(278));

        post("/steps", "{\"amend\": {\"id\": \"B1\", \"by\": \"MM\", \"qty\": 120}}");
        // More quantity costs B1 its place: deleted, then added again behind B2 under the same id.
        Message requeued = watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH);
        assertEquals(List.of("2 0 100.00 " + b1, "0 0 100.00x80 @2 " + b1), updates(requeued));

        post("/steps", "{\"amend\": {\"id\": \"B2\", \"by\": \"MM\", \"qty\": 30}}");
        assertEquals(List.of("1 0 100.00x30 " + b2), updates(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH)),
            "less quantity keeps the place");

        post("/steps", "{\"sell\": {\"id\": \"I1\", \"by\": \"MM\", \"symbol\": \"DEMO\", \"qty\": 50, \"price\": \"100.50\", \"display\": 10}}");
        added = only(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH));
        String iceberg = added.getString(278);
        assertEquals("0 1 100.50x10 @1", update(added), "an iceberg shows its peak");
        post("/steps", "{\"buy\": {\"id\": \"T1\", \"by\": \"TAKER\", \"symbol\": \"DEMO\", \"qty\": 10, \"price\": \"100.50\"}}");
        // A fresh peak goes to the back of the queue: deleted and added again, though it looks the same.
        assertEquals(List.of("2 1 100.50 " + iceberg, "0 1 100.50x10 @1 " + iceberg),
            updates(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH)));

        // An auction refills an iceberg's peak in place: it keeps its priority, so a change with more quantity.
        post("/steps", "{\"buy\": {\"id\": \"T2\", \"by\": \"TAKER\", \"symbol\": \"DEMO\", \"qty\": 4, \"price\": \"100.50\"}}");
        assertEquals(List.of("1 1 100.50x6 " + iceberg), updates(watcher.next(MsgType.MARKET_DATA_INCREMENTAL_REFRESH)));
        post("/steps", """
            [{"halt": "DEMO"},
             {"buy": {"id": "B9", "by": "TAKER", "symbol": "DEMO", "qty": 1, "price": "100.50"}},
             {"resume": "DEMO"}]""");
        List<String> icebergUpdates = new ArrayList<>();
        for (Message message; (message = watcher.inbox.poll(700, TimeUnit.MILLISECONDS)) != null; ) {
            for (String update : updates(message)) if (update.endsWith(" " + iceberg)) icebergUpdates.add(update);
        }
        assertEquals("1 1 100.50x10 " + iceberg, icebergUpdates.get(icebergUpdates.size() - 1), icebergUpdates.toString());
        assertTrue(icebergUpdates.stream().allMatch(u -> u.startsWith("1 ")), icebergUpdates.toString());

        // A snapshot lists the orders in queue order, by OrderID, with their place in the level.
        FixClient late = connect("LATE");
        Message snapshotRequest = marketDataRequest("S", '0', 1, "0");
        snapshotRequest.setBoolean(266, false);
        late.send(snapshotRequest);
        Message snapshot = late.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);
        List<String> orders = new ArrayList<>();
        for (int i = 1; i <= snapshot.getGroupCount(268); i++) {
            Group entry = snapshot.getGroup(i, 268);
            assertFalse(entry.isSetField(278), "FIX 4.4 snapshots have no MDEntryID");
            orders.add(entry.getString(37) + " " + entry.getString(270) + "x" + entry.getString(271) + " @" + entry.getString(290));
        }
        assertEquals(List.of(b2 + " 100.00x30 @1", b1 + " 100.00x80 @2"), orders);
    }

    @Test
    void orderByOrderUpdatesRebuildTheSameQueuesAsSnapshotsAndAddUpToTheLevels() throws Exception {
        FixClient full = connect("FULL");
        FixClient inc = connect("INC");
        FixClient levels = connect("LEVELS");
        Message fullRequest = marketDataRequest("F", '1', 0, "01");
        fullRequest.setBoolean(266, false);
        full.send(fullRequest);
        Message incRequest = marketDataRequest("I", '1', 0, "01");
        incRequest.setInt(265, 1);
        incRequest.setBoolean(266, false);
        inc.send(incRequest);
        levels.send(marketDataRequest("L", '1', 0, "01"));
        Map<String, List<String>> fullQueues = queues(full.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH));
        Map<String, List<String>> incQueues = queues(inc.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH));
        Message levelBook = levels.next(MsgType.MARKET_DATA_SNAPSHOT_FULL_REFRESH);

        java.util.Random random = new java.util.Random(11);
        StringBuilder steps = new StringBuilder("[");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            if (i > 0) steps.append(',');
            String price = new BigDecimal("99.95").add(new BigDecimal(random.nextInt(11)).movePointLeft(2)).toPlainString();
            int roll = random.nextInt(10);
            if (!ids.isEmpty() && roll < 2) {
                steps.append("{\"cancel\": {\"id\": \"").append(ids.remove(random.nextInt(ids.size()))).append("\", \"by\": \"R\"}}");
            } else if (!ids.isEmpty() && roll < 4) {
                steps.append("{\"amend\": {\"id\": \"").append(ids.get(random.nextInt(ids.size()))).append("\", \"by\": \"R\", ")
                    .append(random.nextBoolean() ? "\"qty\": " + (1 + random.nextInt(60)) : "\"price\": \"" + price + "\"")
                    .append("}}");
            } else {
                String id = "R" + i;
                boolean resting = roll < 8;
                if (resting) ids.add(id);
                steps.append("{\"").append(random.nextBoolean() ? "buy" : "sell").append("\": {\"id\": \"").append(id)
                    .append("\", \"by\": \"").append(resting ? "R" : "T").append("\", \"symbol\": \"DEMO\", \"qty\": ")
                    .append(1 + random.nextInt(50)).append(", \"price\": \"").append(price).append('"');
                if (resting && random.nextInt(4) == 0) steps.append(", \"display\": ").append(1 + random.nextInt(5));
                if (resting && random.nextInt(8) == 0) steps.append(", \"hidden\": true");
                steps.append("}}");
            }
        }
        steps.append(']');
        assertTrue(post("/steps", steps.toString()).get("ok").asBoolean());

        int requeues = 0;
        for (Message message; (message = full.inbox.poll(500, TimeUnit.MILLISECONDS)) != null; ) fullQueues = queues(message);
        for (Message message; (message = levels.inbox.poll(500, TimeUnit.MILLISECONDS)) != null; ) levelBook = message;
        for (Message message; (message = inc.inbox.poll(500, TimeUnit.MILLISECONDS)) != null; ) {
            assertEquals(MsgType.MARKET_DATA_INCREMENTAL_REFRESH, message.getHeader().getString(MsgType.FIELD));
            requeues += applyOrders(incQueues, message);
        }
        assertTrue(requeues > 5, "orders that lost their place: " + requeues);
        assertFalse(fullQueues.isEmpty());
        assertEquals(fullQueues, incQueues);
        // Each level is the sum of its orders.
        Map<String, String> fromOrders = new java.util.TreeMap<>();
        fullQueues.forEach((level, queue) -> fromOrders.put(level, level.substring(1) + "x"
            + queue.stream().mapToLong(o -> Long.parseLong(o.substring(o.indexOf('x') + 1))).sum() + "/" + queue.size()));
        assertEquals(snapshot(levelBook), fromOrders);
    }

    /** Order-by-order snapshot: per side and price, the orders as "id x size" in queue (290) order. */
    private static Map<String, List<String>> queues(Message snapshot) throws FieldNotFound {
        Map<String, java.util.TreeMap<Integer, String>> byPosition = new java.util.TreeMap<>();
        for (int i = 1; i <= snapshot.getGroupCount(268); i++) {
            Group entry = snapshot.getGroup(i, 268);
            String old = byPosition.computeIfAbsent(entry.getChar(269) + entry.getString(270), k -> new java.util.TreeMap<>())
                .put(entry.getInt(290), entry.getString(37) + "x" + entry.getString(271));
            assertNull(old, "two orders in one place");
        }
        Map<String, List<String>> out = new java.util.TreeMap<>();
        byPosition.forEach((level, queue) -> {
            assertEquals(queue.size(), queue.lastKey(), "places run 1.." + queue.size() + " in " + level);
            out.put(level, new ArrayList<>(queue.values()));
        });
        return out;
    }

    /** Applies an order-by-order incremental refresh; returns how many orders were deleted and added again. */
    private static int applyOrders(Map<String, List<String>> queues, Message message) throws FieldNotFound {
        int requeues = 0;
        java.util.Set<String> deleted = new java.util.HashSet<>();
        for (int i = 1; i <= message.getGroupCount(268); i++) {
            Group entry = message.getGroup(i, 268);
            String id = entry.getString(278);
            assertEquals(id, entry.getString(37));
            String level = entry.getChar(269) + entry.getString(270);
            List<String> queue = queues.computeIfAbsent(level, k -> new ArrayList<>());
            int at = -1;
            for (int j = 0; j < queue.size(); j++) if (queue.get(j).startsWith(id + "x")) at = j;
            switch (entry.getChar(279)) {
                case '2' -> {
                    assertTrue(at >= 0, "delete of an order the client does not have: " + id);
                    queue.remove(at);
                    deleted.add(id);
                }
                case '1' -> {
                    assertTrue(at >= 0, "change of an order the client does not have: " + id);
                    assertFalse(entry.isSetField(290));
                    queue.set(at, id + "x" + entry.getString(271));
                }
                default -> {
                    assertEquals(-1, at, "new order the client already has: " + id);
                    queue.add(entry.getInt(290) - 1, id + "x" + entry.getString(271));
                    if (deleted.contains(id)) requeues++;
                }
            }
            if (queue.isEmpty()) queues.remove(level);
        }
        return requeues;
    }

    /** The only entry of an incremental refresh. */
    private static Group only(Message refresh) throws FieldNotFound {
        assertEquals(1, refresh.getGroupCount(268), refresh.toString());
        return refresh.getGroup(1, 268);
    }

    /** "action side price x size @position", without the id. */
    private static String update(Group entry) throws FieldNotFound {
        return entry.getChar(279) + " " + entry.getChar(269) + " " + entry.getString(270)
            + (entry.isSetField(271) ? "x" + entry.getString(271) : "") + (entry.isSetField(290) ? " @" + entry.getString(290) : "");
    }

    /** Every entry of an incremental refresh as "action side price x size @position id". */
    private static List<String> updates(Message refresh) throws FieldNotFound {
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= refresh.getGroupCount(268); i++) {
            Group entry = refresh.getGroup(i, 268);
            out.add(update(entry) + " " + entry.getString(278));
        }
        return out;
    }

    private static Message marketDataRequest(String id, char subscription, int depth, String types) {
        return marketDataRequest("DEMO", id, subscription, depth, types);
    }

    private static Message marketDataRequest(String symbolName, String id, char subscription, int depth, String types) {
        quickfix.fix44.MarketDataRequest request = new quickfix.fix44.MarketDataRequest();
        request.setString(262, id);
        request.setChar(263, subscription);
        request.setInt(264, depth);
        for (char type : types.toCharArray()) {
            quickfix.fix44.MarketDataRequest.NoMDEntryTypes group = new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
            group.setChar(269, type);
            request.addGroup(group);
        }
        quickfix.fix44.MarketDataRequest.NoRelatedSym symbol = new quickfix.fix44.MarketDataRequest.NoRelatedSym();
        symbol.setString(55, symbolName);
        request.addGroup(symbol);
        return request;
    }

    /** Entries of one type as "price x size" (plus "/orders" for book levels). */
    private static List<String> entries(Message snapshot, char type) throws Exception {
        List<String> out = new ArrayList<>();
        for (int i = 1; i <= snapshot.getGroupCount(268); i++) {
            quickfix.Group entry = snapshot.getGroup(i, 268);
            if (entry.getChar(269) != type) continue;
            String text = entry.getString(270) + "x" + entry.getString(271);
            if (entry.isSetField(346)) text += "/" + entry.getInt(346);
            out.add(text);
        }
        return out;
    }

    private static Message replace(String orig, String clOrdId, String qty, String price) {
        quickfix.fix44.OrderCancelReplaceRequest replace = new quickfix.fix44.OrderCancelReplaceRequest();
        replace.setString(41, orig);
        replace.setString(11, clOrdId);
        replace.setString(55, "DEMO");
        replace.setChar(54, '1');
        replace.setChar(40, '2');
        replace.setString(38, qty);
        replace.setString(44, price);
        replace.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        return replace;
    }

    // ------------------------------------------------------------------ helpers

    private static String comparable(Event event) {
        return Json.write(Json.event(event));
    }

    private JsonNode awaitOrder(String participant, String clOrdId, String status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        JsonNode order = null;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = http.send(request("GET", "/orders/" + participant + "/" + clOrdId, null),
                HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                order = Json.JSON.readTree(response.body());
                if (status.equals(order.get("status").asText())) return order;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("order " + clOrdId + " never reached " + status + ": " + order);
    }

    private JsonNode post(String path, String body) throws Exception {
        return Json.JSON.readTree(http.send(request("POST", path, body), HttpResponse.BodyHandlers.ofString()).body());
    }

    /** POST to another venue started by the test. */
    private JsonNode post(LiveVenue venue, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + venue.httpPort() + path))
            .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        JsonNode answer = Json.JSON.readTree(http.send(request, HttpResponse.BodyHandlers.ofString()).body());
        assertTrue(answer.path("ok").asBoolean(true), answer.toString());
        return answer;
    }

    private JsonNode get(String path) throws Exception {
        return Json.JSON.readTree(text(path));
    }

    private String text(String path) throws Exception {
        HttpResponse<String> response = http.send(request("GET", path, null), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    private int status(String method, String path, String body) throws Exception {
        return http.send(request(method, path, body), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private HttpRequest request(String method, String path, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + live.httpPort() + path))
            .timeout(Duration.ofSeconds(10));
        if (body == null) return builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
        return builder.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body)).build();
    }

    public static Message newOrder(String clOrdId, char side, long qty, String price) {
        return newOrder("DEMO", clOrdId, side, qty, price);
    }

    public static Message newOrder(String symbol, String clOrdId, char side, long qty, String price) {
        quickfix.fix44.NewOrderSingle order = new quickfix.fix44.NewOrderSingle();
        order.setString(11, clOrdId);
        order.setString(55, symbol);
        order.setChar(54, side);
        order.setChar(40, '2');
        order.setString(38, Long.toString(qty));
        order.setString(44, price);
        order.setChar(59, '0');
        order.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        return order;
    }

    private static Message securityStatusRequest(String reqId, String symbol, char subscription) {
        Message request = new quickfix.fix44.SecurityStatusRequest();
        request.setString(324, reqId);
        request.setString(55, symbol);
        request.setChar(263, subscription);
        return request;
    }

    private static Message cancel(String origClOrdId, String clOrdId) {
        quickfix.fix44.OrderCancelRequest cancel = new quickfix.fix44.OrderCancelRequest();
        cancel.setString(41, origClOrdId);
        cancel.setString(11, clOrdId);
        cancel.setString(55, "DEMO");
        cancel.setChar(54, '2');
        cancel.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        return cancel;
    }

    /** HandlInst (21), required in FIX 4.2 orders and replaces. */
    private static Message handled(Message order) {
        order.setChar(21, '1');
        return order;
    }

    private FixClient connect(String participant) throws Exception {
        FixClient client = new FixClient(participant, live.fixPort());
        clients.add(client);
        return client;
    }

    /** A minimal FIX 4.4 initiator that queues every application message it receives. */
    public static final class FixClient implements Application {
        final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
        /** Session-level messages seen, as "in 4" / "out 2" (direction and MsgType). */
        final List<String> admin = java.util.Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch loggedOn = new CountDownLatch(1);
        /** One permit per logon after the first, and per logout. */
        public final java.util.concurrent.Semaphore logons = new java.util.concurrent.Semaphore(0);
        public final java.util.concurrent.Semaphore logouts = new java.util.concurrent.Semaphore(0);
        private final SocketInitiator initiator;
        private volatile SessionID session;

        public FixClient(String participant, int port) throws Exception {
            this(participant, port, "FIX.4.4");
        }

        /** A client of the given FIX version, validating everything it receives against that version's dictionary. */
        public FixClient(String participant, int port, String beginString) throws Exception {
            SessionSettings settings = new SessionSettings();
            SessionID id = new SessionID(beginString, participant, "LIMITFORGE");
            settings.setString(id, "ConnectionType", "initiator");
            settings.setString(id, "SocketConnectHost", "127.0.0.1");
            settings.setLong(id, "SocketConnectPort", port);
            settings.setString(id, "StartTime", "00:00:00");
            settings.setString(id, "EndTime", "00:00:00");
            settings.setString(id, "HeartBtInt", "30");
            settings.setString(id, "ReconnectInterval", "1");
            settings.setString(id, "ResetOnLogon", "Y");
            settings.setString(id, "UseDataDictionary", "Y");
            settings.setString(id, "DataDictionary", beginString.replace("FIX.", "FIX").replace(".", "") + ".xml");
            initiator = new SocketInitiator(this, new MemoryStoreFactory(), settings, new SLF4JLogFactory(settings),
                new DefaultMessageFactory());
            initiator.start();
            if (!loggedOn.await(10, TimeUnit.SECONDS)) throw new AssertionError(participant + " did not log on");
            logons.drainPermits();
        }

        public void send(Message message) throws Exception {
            assertTrue(Session.sendToTarget(message, session));
        }

        public Message next(String msgType) throws Exception {
            Message message = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "no " + msgType + " within 5s");
            assertEquals(msgType, message.getHeader().getString(MsgType.FIELD), message.toString());
            return message;
        }

        public void close() {
            initiator.stop(true);
        }

        @Override
        public void onCreate(SessionID sessionId) {
        }

        @Override
        public void onLogon(SessionID sessionId) {
            session = sessionId;
            loggedOn.countDown();
            logons.release();
        }

        @Override
        public void onLogout(SessionID sessionId) {
            logouts.release();
        }

        @Override
        public void toAdmin(Message message, SessionID sessionId) {
            admin.add("out " + type(message));
        }

        @Override
        public void fromAdmin(Message message, SessionID sessionId) {
            admin.add("in " + type(message));
        }

        private static String type(Message message) {
            try {
                String type = message.getHeader().getString(MsgType.FIELD);
                return message.isSetField(123) && message.getBoolean(123) ? type + " gap fill" : type;
            } catch (FieldNotFound e) {
                return "?";
            }
        }

        @Override
        public void toApp(Message message, SessionID sessionId) {
        }

        @Override
        public void fromApp(Message message, SessionID sessionId) throws FieldNotFound {
            inbox.add(message);
        }
    }
}
