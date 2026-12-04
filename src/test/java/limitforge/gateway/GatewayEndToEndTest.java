package limitforge.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.SLF4JLogFactory;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.SocketInitiator;
import quickfix.field.MsgType;

/** Drives a served venue the way a trading system under test would: FIX order entry plus HTTP control. */
class GatewayEndToEndTest {
    private LiveVenue live;
    private final List<FixClient> clients = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        ServerOptions options = new ServerOptions();
        options.venue = ServerOptions.demoVenue();
        options.fixPort = 0;
        options.httpPort = 0;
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

    private static Message newOrder(String clOrdId, char side, long qty, String price) {
        quickfix.fix44.NewOrderSingle order = new quickfix.fix44.NewOrderSingle();
        order.setString(11, clOrdId);
        order.setString(55, "DEMO");
        order.setChar(54, side);
        order.setChar(40, '2');
        order.setString(38, Long.toString(qty));
        order.setString(44, price);
        order.setChar(59, '0');
        order.setUtcTimeStamp(60, java.time.LocalDateTime.now(), true);
        return order;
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

    private FixClient connect(String participant) throws Exception {
        FixClient client = new FixClient(participant, live.fixPort());
        clients.add(client);
        return client;
    }

    /** A minimal FIX 4.4 initiator that queues every application message it receives. */
    static final class FixClient implements Application {
        private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
        private final CountDownLatch loggedOn = new CountDownLatch(1);
        private final SocketInitiator initiator;
        private volatile SessionID session;

        FixClient(String participant, int port) throws Exception {
            SessionSettings settings = new SessionSettings();
            SessionID id = new SessionID("FIX.4.4", participant, "LIMITFORGE");
            settings.setString(id, "ConnectionType", "initiator");
            settings.setString(id, "SocketConnectHost", "127.0.0.1");
            settings.setLong(id, "SocketConnectPort", port);
            settings.setString(id, "StartTime", "00:00:00");
            settings.setString(id, "EndTime", "00:00:00");
            settings.setString(id, "HeartBtInt", "30");
            settings.setString(id, "ReconnectInterval", "1");
            settings.setString(id, "ResetOnLogon", "Y");
            settings.setString(id, "UseDataDictionary", "Y");
            settings.setString(id, "DataDictionary", "FIX44.xml");
            initiator = new SocketInitiator(this, new MemoryStoreFactory(), settings, new SLF4JLogFactory(settings),
                new DefaultMessageFactory());
            initiator.start();
            if (!loggedOn.await(10, TimeUnit.SECONDS)) throw new AssertionError(participant + " did not log on");
        }

        void send(Message message) throws Exception {
            assertTrue(Session.sendToTarget(message, session));
        }

        Message next(String msgType) throws Exception {
            Message message = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "no " + msgType + " within 5s");
            assertEquals(msgType, message.getHeader().getString(MsgType.FIELD), message.toString());
            return message;
        }

        void close() {
            initiator.stop(true);
        }

        @Override
        public void onCreate(SessionID sessionId) {
        }

        @Override
        public void onLogon(SessionID sessionId) {
            session = sessionId;
            loggedOn.countDown();
        }

        @Override
        public void onLogout(SessionID sessionId) {
        }

        @Override
        public void toAdmin(Message message, SessionID sessionId) {
        }

        @Override
        public void fromAdmin(Message message, SessionID sessionId) {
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
