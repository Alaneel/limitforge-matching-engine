package limitforge.gateway;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.NewOrder;
import limitforge.core.OrderStatus;
import limitforge.core.OrderType;
import limitforge.core.OrderView;
import limitforge.core.RejectCode;
import limitforge.core.Side;
import limitforge.core.TimeInForce;
import limitforge.core.Venue;
import limitforge.scenario.Command;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import quickfix.Application;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.FieldNotFound;
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.RejectLogon;
import quickfix.SLF4JLogFactory;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.SessionSettings;
import quickfix.SocketAcceptor;
import quickfix.UnsupportedMessageType;
import quickfix.field.MsgType;
import quickfix.mina.acceptor.DynamicAcceptorSessionProvider;

/**
 * FIX 4.4 order entry: NewOrderSingle (D), OrderCancelRequest (F) and OrderCancelReplaceRequest
 * (G) in; ExecutionReport (8) and OrderCancelReject (9) out. Any SenderCompID may log on; it is the
 * participant id.
 */
final class FixGateway implements Application {
    private static final Logger log = LoggerFactory.getLogger(FixGateway.class);

    private final LiveVenue live;
    private final ServerOptions options;
    private final Map<String, SessionID> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> ackDelays = new ConcurrentHashMap<>();
    private final Map<String, java.util.ArrayDeque<Pending>> pending = new java.util.HashMap<>();
    private final ScheduledExecutorService outbound = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "limitforge-fix-out");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong execIds = new AtomicLong();
    private final LocalDate sessionDate = LocalDate.now(ZoneOffset.UTC);
    private final MarketDataFeed marketData = new MarketDataFeed(this, sessionDate);
    private SocketAcceptor acceptor;
    private int port;

    private FixGateway(LiveVenue live, ServerOptions options) {
        this.live = live;
        this.options = options;
    }

    static FixGateway start(LiveVenue live, ServerOptions options) {
        FixGateway gateway = new FixGateway(live, options);
        gateway.port = options.fixPort == 0 ? Ports.free() : options.fixPort;
        try {
            SessionSettings settings = new SessionSettings();
            settings.setString("ConnectionType", "acceptor");
            settings.setString("NonStopSession", "Y");
            settings.setString("UseDataDictionary", "Y");
            settings.setString("DataDictionary", "FIX44.xml");
            settings.setString("ValidateUserDefinedFields", "N");
            settings.setString("ResetOnLogon", "Y");
            settings.setString("ResetOnLogout", "Y");
            settings.setString("ResetOnDisconnect", "Y");
            settings.setString("HeartBtInt", "30");
            settings.setString("SocketAcceptAddress", options.bind);
            settings.setString("SocketAcceptPort", Integer.toString(gateway.port));
            SessionID template = new SessionID("FIX.4.4", options.senderCompId, "*");
            settings.setString(template, "AcceptorTemplate", "Y");
            MemoryStoreFactory store = new MemoryStoreFactory();
            SLF4JLogFactory logs = new SLF4JLogFactory(settings);
            DefaultMessageFactory messages = new DefaultMessageFactory();
            gateway.acceptor = new SocketAcceptor(gateway, store, settings, logs, messages);
            gateway.acceptor.setSessionProvider(new InetSocketAddress(options.bind, gateway.port),
                new DynamicAcceptorSessionProvider(settings, template, gateway, store, logs, messages));
            gateway.acceptor.start();
        } catch (ConfigError e) {
            throw new IllegalStateException("cannot start FIX acceptor: " + e.getMessage(), e);
        }
        return gateway;
    }

    int port() {
        return port;
    }

    void stop() {
        if (acceptor != null) acceptor.stop(true);
        outbound.shutdownNow();
    }

    /** Fault injection: delay every message to this participant by the given time. */
    void setAckDelay(String participant, long millis) {
        if (millis <= 0) ackDelays.remove(participant);
        else ackDelays.put(participant, millis);
    }

    // ------------------------------------------------------------------ session callbacks

    @Override
    public void onCreate(SessionID sessionId) {
    }

    @Override
    public void onLogon(SessionID sessionId) {
        sessions.put(sessionId.getTargetCompID(), sessionId);
        log.info("FIX logon {}", sessionId.getTargetCompID());
    }

    @Override
    public void onLogout(SessionID sessionId) {
        String participant = sessionId.getTargetCompID();
        if (sessions.remove(participant, sessionId)) {
            try {
                live.disconnected(participant);
            } catch (IllegalStateException e) {
                log.debug("venue already stopped; ignoring logout of {}", participant);
            }
        }
        log.info("FIX logout {}", participant);
    }

    @Override
    public void toAdmin(Message message, SessionID sessionId) {
    }

    @Override
    public void fromAdmin(Message message, SessionID sessionId) throws RejectLogon {
        try {
            if (MsgType.LOGON.equals(message.getHeader().getString(MsgType.FIELD))
                && !live.admit(sessionId.getTargetCompID())) {
                throw new RejectLogon("Unknown participant " + sessionId.getTargetCompID());
            }
        } catch (FieldNotFound e) {
            throw new RejectLogon("Missing MsgType");
        }
    }

    @Override
    public void toApp(Message message, SessionID sessionId) {
    }

    @Override
    public void fromApp(Message message, SessionID sessionId) throws FieldNotFound, UnsupportedMessageType {
        String participant = sessionId.getTargetCompID();
        String type = message.getHeader().getString(MsgType.FIELD);
        switch (type) {
            case MsgType.ORDER_SINGLE -> newOrder(message, participant, sessionId);
            case MsgType.ORDER_CANCEL_REQUEST -> live.applyFromFix(new Command.Cancel(participant,
                message.getString(41), message.getString(11)));
            case MsgType.ORDER_CANCEL_REPLACE_REQUEST -> replace(message, participant, sessionId);
            case MsgType.MARKET_DATA_REQUEST -> live.query(venue -> {
                try {
                    marketData.request(message, participant, sessionId, venue);
                } catch (FieldNotFound e) {
                    throw new IllegalArgumentException("MarketDataRequest is missing tag " + e.field, e);
                }
                return null;
            });
            default -> throw new UnsupportedMessageType();
        }
    }

    private void replace(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String orig = message.getString(41);
        String clOrdId = message.getString(11);
        Long quantity = null;
        if (message.isSetField(38)) {
            quantity = wholeQuantity(message.getString(38));
            if (quantity == null) {
                sendReplaceReject(sessionId, participant, orig, clOrdId, "OrderQty(38) must be a whole number");
                return;
            }
        }
        BigDecimal price = message.isSetField(44) ? new BigDecimal(message.getString(44)) : null;
        // Only quantity and price can change; refuse rather than silently ignore other changes.
        Character ordType = message.isSetField(40) ? message.getChar(40) : null;
        Character tif = message.isSetField(59) ? message.getChar(59) : null;
        OrderView current = live.query(venue -> venue.order(participant, orig));
        if (current != null) {
            char currentType = current.orderType() == OrderType.MARKET ? '1' : '2';
            String problem = ordType != null && ordType != currentType ? "OrdType(40) cannot be changed by a replace"
                : tif != null && tif(tif) != current.timeInForce() ? "TimeInForce(59) cannot be changed by a replace"
                : null;
            if (problem != null) {
                sendReplaceReject(sessionId, participant, orig, clOrdId, problem);
                return;
            }
        }
        live.applyFromFix(new Command.Amend(participant, orig, clOrdId, quantity, price));
    }

    private void sendReplaceReject(SessionID sessionId, String participant, String orig, String clOrdId, String text) {
        OrderView order = live.query(venue -> venue.order(participant, orig));
        Message reject = new quickfix.fix44.OrderCancelReject();
        reject.setString(37, order == null ? "NONE" : Long.toString(order.orderId()));
        reject.setString(11, clOrdId);
        reject.setString(41, orig);
        reject.setChar(39, order == null ? '8' : status(order.status()));
        reject.setChar(434, '2');
        reject.setInt(102, order == null ? 1 : 99);
        reject.setString(58, text);
        deliver(participant, sessionId, reject);
    }

    private void newOrder(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String clOrdId = message.getString(11);
        String symbol = message.getString(55);
        char sideCode = message.getChar(54);
        char ordType = message.getChar(40);
        Side side = sideCode == '1' ? Side.BUY : sideCode == '2' ? Side.SELL : null;
        OrderType type = ordType == '1' ? OrderType.MARKET : ordType == '2' ? OrderType.LIMIT : null;
        TimeInForce tif = message.isSetField(59) ? tif(message.getChar(59)) : TimeInForce.DAY;
        Long quantity = wholeQuantity(message.getString(38));
        if (side == null || type == null || tif == null || quantity == null) {
            String problem = side == null ? "Side(54) must be 1 or 2"
                : type == null ? "OrdType(40) must be 1 (market) or 2 (limit)"
                : tif == null ? "TimeInForce(59) must be 0, 1, 2, 3, 4 or 7"
                : "OrderQty(38) must be a whole number";
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, problem);
            return;
        }
        BigDecimal price = type == OrderType.LIMIT && message.isSetField(44) ? new BigDecimal(message.getString(44)) : null;
        live.applyFromFix(new Command.Submit(new NewOrder(participant, clOrdId, symbol, side, type, tif, quantity, price, null)));
    }

    private static Long wholeQuantity(String text) {
        try {
            BigDecimal value = new BigDecimal(text);
            return value.stripTrailingZeros().scale() <= 0 ? value.longValueExact() : null;
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    private static TimeInForce tif(char code) {
        return switch (code) {
            case '0' -> TimeInForce.DAY;
            case '1' -> TimeInForce.GTC;
            case '2' -> TimeInForce.AT_THE_OPEN;
            case '3' -> TimeInForce.IOC;
            case '4' -> TimeInForce.FOK;
            case '7' -> TimeInForce.AT_THE_CLOSE;
            default -> null;
        };
    }

    // ------------------------------------------------------------------ events → FIX (event-loop thread)

    void onEvent(Event event, Venue venue) {
        marketData.onEvent(event);
        Message message = toFix(event, venue);
        if (message == null) return;
        String participant = participantOf(event);
        SessionID sessionId = sessions.get(participant);
        if (sessionId == null) return;
        deliver(participant, sessionId, message);
    }

    /** Event-loop thread: publishes market data for whatever the last command changed. */
    void flushMarketData(Venue venue) {
        marketData.flush(venue);
    }

    /** Event-loop thread. */
    void marketDataDisconnected(String participant) {
        marketData.disconnected(participant);
    }

    /** Event-loop thread: the venue was reset; subscribers get a fresh snapshot. */
    void marketDataReset(Venue venue) {
        marketData.reset();
        marketData.flush(venue);
    }

    /**
     * Sends after the participant's configured delay, never ahead of a message queued earlier for
     * the same participant: lowering the delay must not reorder the stream. Messages wait in a FIFO
     * per participant and are only ever sent from its head.
     */
    void deliver(String participant, SessionID sessionId, Message message) {
        long delay = TimeUnit.MILLISECONDS.toNanos(ackDelays.getOrDefault(participant, 0L));
        synchronized (pending) {
            java.util.ArrayDeque<Pending> queue = pending.computeIfAbsent(participant, p -> new java.util.ArrayDeque<>());
            long due = System.nanoTime() + delay;
            if (!queue.isEmpty() && queue.peekLast().due() > due) due = queue.peekLast().due();
            queue.addLast(new Pending(due, sessionId, message));
            outbound.schedule(() -> drain(participant), due - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
    }

    private void drain(String participant) {
        List<Pending> ready = new ArrayList<>();
        synchronized (pending) {
            java.util.ArrayDeque<Pending> queue = pending.get(participant);
            while (queue != null && !queue.isEmpty() && queue.peekFirst().due() <= System.nanoTime()) {
                ready.add(queue.pollFirst());
            }
        }
        for (Pending item : ready) send(item.message(), item.sessionId());
    }

    private record Pending(long due, SessionID sessionId, Message message) {
    }

    private void send(Message message, SessionID sessionId) {
        try {
            Session.sendToTarget(message, sessionId);
        } catch (SessionNotFound e) {
            log.warn("FIX session {} gone; dropped {}", sessionId, message);
        }
    }

    private static String participantOf(Event event) {
        if (event instanceof Event.OrderAccepted e) return e.participant();
        if (event instanceof Event.OrderRejected e) return e.participant();
        if (event instanceof Event.Fill e) return e.participant();
        if (event instanceof Event.OrderCancelled e) return e.participant();
        if (event instanceof Event.OrderReplaced e) return e.participant();
        if (event instanceof Event.CancelRejected e) return e.participant();
        return null;
    }

    private Message toFix(Event event, Venue venue) {
        if (event instanceof Event.OrderAccepted e) {
            Message er = executionReport(venue.order(e.orderId()), '0', e.clOrdId(), null, event);
            return er;
        }
        if (event instanceof Event.OrderRejected e) {
            Message er = report("NONE", e.clOrdId(), null, '8', '8', e.symbol(), e.side(), 0, 0, BigDecimal.ZERO, event);
            er.setInt(103, ordRejReason(e.code()));
            er.setString(58, e.code() + ": " + e.text());
            return er;
        }
        if (event instanceof Event.Fill e) {
            Message er = executionReport(venue.order(e.orderId()), 'F', e.clOrdId(), null, event);
            er.setString(31, e.price().toPlainString());
            er.setString(32, Long.toString(e.quantity()));
            er.setString(151, Long.toString(e.leavesQty()));
            er.setString(14, Long.toString(e.cumQty()));
            er.setString(6, e.avgPrice().toPlainString());
            er.setChar(39, status(e.status()));
            // LastLiquidityInd: FIX 4.4 only defines 1 (added), 2 (removed) and 3 (routed out); auction
            // fills carry none, because standard dictionaries reject other values.
            if (e.liquidity() != limitforge.core.Liquidity.AUCTION) er.setChar(851, e.liquidity() == limitforge.core.Liquidity.MAKER ? '1' : '2');
            er.setString(527, "T" + e.tradeId()); // SecondaryExecID: same on both sides of a trade (TrdMatchID 880 is not in the FIX 4.4 ER)
            return er;
        }
        if (event instanceof Event.OrderCancelled e) {
            boolean expired = e.status() == OrderStatus.EXPIRED;
            String orig = e.reason() == CancelReason.REQUESTED ? e.origClOrdId() : null;
            Message er = executionReport(venue.order(e.orderId()), expired ? 'C' : '4', e.clOrdId(), orig, event);
            er.setString(58, e.reason().name());
            return er;
        }
        if (event instanceof Event.OrderReplaced e) {
            return executionReport(venue.order(e.orderId()), '5', e.clOrdId(), e.origClOrdId(), event);
        }
        if (event instanceof Event.CancelRejected e) {
            Message reject = new quickfix.fix44.OrderCancelReject();
            OrderView order = e.origClOrdId() == null ? null : venue.order(e.participant(), e.origClOrdId());
            reject.setString(37, order == null ? "NONE" : Long.toString(order.orderId()));
            reject.setString(11, e.clOrdId() == null ? "NONE" : e.clOrdId());
            reject.setString(41, e.origClOrdId() == null ? "NONE" : e.origClOrdId());
            reject.setChar(39, order == null ? '8' : status(order.status()));
            reject.setChar(434, e.responseTo() == Event.RequestType.CANCEL ? '1' : '2');
            reject.setInt(102, switch (e.code()) {
                case TOO_LATE -> 0;
                case UNKNOWN_ORDER -> 1;
                case DUPLICATE_CLORDID -> 6;
                default -> 99;
            });
            reject.setString(58, e.code() + ": " + e.text());
            return reject;
        }
        return null;
    }

    private Message executionReport(OrderView order, char execType, String clOrdId, String origClOrdId, Event event) {
        Message er = report(Long.toString(order.orderId()), clOrdId, origClOrdId, execType, status(order.status()),
            order.symbol(), order.side(), order.cumQty(), order.leavesQty(),
            order.avgPrice() == null ? BigDecimal.ZERO : order.avgPrice(), event);
        er.setString(38, Long.toString(order.quantity()));
        er.setChar(40, order.orderType() == OrderType.MARKET ? '1' : '2');
        if (order.price() != null) er.setString(44, order.price().toPlainString());
        er.setChar(59, switch (order.timeInForce()) {
            case DAY -> '0';
            case GTC -> '1';
            case AT_THE_OPEN -> '2';
            case IOC -> '3';
            case FOK -> '4';
            case AT_THE_CLOSE -> '7';
        });
        return er;
    }

    private Message report(String orderId, String clOrdId, String origClOrdId, char execType, char ordStatus,
                           String symbol, Side side, long cumQty, long leavesQty, BigDecimal avgPx, Event event) {
        Message er = new quickfix.fix44.ExecutionReport();
        er.setString(37, orderId);
        er.setString(17, "E" + execIds.incrementAndGet());
        if (clOrdId != null) er.setString(11, clOrdId);
        if (origClOrdId != null) er.setString(41, origClOrdId);
        er.setChar(150, execType);
        er.setChar(39, ordStatus);
        er.setString(55, symbol == null ? "NONE" : symbol);
        er.setChar(54, side == Side.SELL ? '2' : '1');
        er.setString(151, Long.toString(leavesQty));
        er.setString(14, Long.toString(cumQty));
        er.setString(6, avgPx.toPlainString());
        er.setUtcTimeStamp(60, LocalDateTime.of(sessionDate, event.time()), true);
        return er;
    }

    private static char status(OrderStatus status) {
        return switch (status) {
            case NEW -> '0';
            case PARTIALLY_FILLED -> '1';
            case FILLED -> '2';
            case CANCELLED -> '4';
            case EXPIRED -> 'C';
        };
    }

    private static int ordRejReason(RejectCode code) {
        return switch (code) {
            case UNKNOWN_SYMBOL -> 1;
            case MARKET_CLOSED -> 2;
            case EXCEEDS_MAX_QUANTITY -> 3;
            case DUPLICATE_CLORDID -> 6;
            case INVALID_QUANTITY -> 13;
            default -> 99;
        };
    }

    private void sendGatewayReject(SessionID sessionId, String participant, String clOrdId, String symbol, char side,
                                   String text) {
        Message er = new quickfix.fix44.ExecutionReport();
        er.setString(37, "NONE");
        er.setString(17, "E" + execIds.incrementAndGet());
        er.setString(11, clOrdId);
        er.setChar(150, '8');
        er.setChar(39, '8');
        er.setString(55, symbol);
        er.setChar(54, side);
        er.setString(151, "0");
        er.setString(14, "0");
        er.setString(6, "0");
        er.setInt(103, 11); // unsupported order characteristic
        er.setString(58, text);
        deliver(participant, sessionId, er);
    }
}
