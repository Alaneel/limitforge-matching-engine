package limitforge.gateway;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.LinkedHashMap;
import limitforge.core.QuoteResult;
import limitforge.core.QuoteEntry;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.NewOrder;
import limitforge.core.OrderStatus;
import limitforge.core.OrderType;
import limitforge.core.OrderView;
import limitforge.core.RejectCode;
import limitforge.core.ShortSale;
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
import quickfix.Group;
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
    /** TradingSessionID (336) on reports of an extended-hours order: NYSE Pillar's 6, early, core and late. */
    static final String EXTENDED_SESSIONS = "6";

    private final LiveVenue live;
    private final ServerOptions options;
    private final Map<String, SessionID> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> ackDelays = new ConcurrentHashMap<>();
    private final Map<String, Integer> drops = new ConcurrentHashMap<>();
    private final Map<String, Integer> duplicates = new ConcurrentHashMap<>();
    /** participant → how many sequence numbers to skip before its next order-entry response */
    private final Map<String, Integer> gaps = new ConcurrentHashMap<>();
    private final java.util.Set<String> pendingStates = ConcurrentHashMap.newKeySet();
    /** Event-loop thread: the new order whose acceptance or rejection gets a Pending New first. */
    private NewOrder pendingNew;
    /** Event-loop thread: the new order being applied, so its reject can echo a short sale Side (5 or 6). */
    private NewOrder submitting;
    private final Map<String, java.util.ArrayDeque<Pending>> pending = new java.util.HashMap<>();
    private final ScheduledExecutorService outbound = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "limitforge-fix-out");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong execIds = new AtomicLong();
    /** Venue resets so far (event-loop thread only). */
    private long resets;
    /** Date of the venue's first trading day; later days (Venue.nextDay) follow it. */
    /** The venue's current trading day (event-loop thread only). */
    private int day = 1;
    private final MarketDataFeed marketData = new MarketDataFeed(this);
    private final SecurityStatusFeed securityStatus = new SecurityStatusFeed(this);
    private final TradingSessionFeed tradingSession = new TradingSessionFeed(this);
    private final TradeCaptureReports tradeCapture;
    private SocketAcceptor acceptor;
    private int port;

    private FixGateway(LiveVenue live, ServerOptions options) {
        this.live = live;
        this.options = options;
        this.tradeCapture = new TradeCaptureReports(this, options);
    }

    static FixGateway start(LiveVenue live, ServerOptions options) {
        FixGateway gateway = new FixGateway(live, options);
        // A free port can be taken by another socket before the acceptor binds it: with port 0, try another.
        for (int attempt = 1; ; attempt++) {
            gateway.port = options.fixPort == 0 ? Ports.free() : options.fixPort;
            try {
                gateway.startAcceptor();
                return gateway;
            } catch (RuntimeException e) {
                gateway.stopFailedAcceptor();
                if (options.fixPort != 0 || attempt == 5) throw e;
                log.info("FIX port {} was taken before binding ({}); trying another", gateway.port, e.getMessage());
            }
        }
    }

    /**
     * Releases an acceptor whose start failed. QuickFIX/J marks it started before binding, and its
     * stop then fails on the message thread that never ran; what it could release is released.
     */
    private void stopFailedAcceptor() {
        if (acceptor == null) return;
        try {
            acceptor.stop(true);
        } catch (RuntimeException e) {
            log.debug("stopping the FIX acceptor that failed to start: {}", e.toString());
        }
        acceptor = null;
    }

    private void startAcceptor() {
        FixGateway gateway = this;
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
            settings.setString("SocketAcceptAddress", gateway.options.bind);
            settings.setString("SocketAcceptPort", Integer.toString(gateway.port));
            SessionID template = new SessionID("FIX.4.4", options.senderCompId, "*");
            settings.setString(template, "AcceptorTemplate", "Y");
            SessionID template42 = new SessionID(Fix42.BEGIN_STRING, options.senderCompId, "*");
            settings.setString(template42, "AcceptorTemplate", "Y");
            settings.setString(template42, "DataDictionary", "FIX42.xml");
            MemoryStoreFactory store = new MemoryStoreFactory();
            SLF4JLogFactory logs = new SLF4JLogFactory(settings);
            DefaultMessageFactory messages = new DefaultMessageFactory();
            gateway.acceptor = new SocketAcceptor(gateway, store, settings, logs, messages);
            gateway.acceptor.setSessionProvider(new InetSocketAddress(options.bind, gateway.port),
                new DynamicAcceptorSessionProvider(settings, List.of(
                    new DynamicAcceptorSessionProvider.TemplateMapping(
                        new SessionID(Fix42.BEGIN_STRING, DynamicAcceptorSessionProvider.WILDCARD, DynamicAcceptorSessionProvider.WILDCARD),
                        template42),
                    new DynamicAcceptorSessionProvider.TemplateMapping(
                        new SessionID("FIX.4.4", DynamicAcceptorSessionProvider.WILDCARD, DynamicAcceptorSessionProvider.WILDCARD),
                        template)),
                    gateway, store, logs, messages));
            gateway.acceptor.start();
        } catch (ConfigError e) {
            throw new IllegalStateException("cannot start FIX acceptor: " + e.getMessage(), e);
        }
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

    /**
     * Fault injection: silently lose the participant's next {@code count} order-entry responses
     * (ExecutionReport, OrderCancelReject, OrderMassCancelReport). The venue state changes as usual;
     * only the message never arrives. Status request answers and market data are never dropped.
     */
    void dropNext(String participant, int count) {
        if (count <= 0) drops.remove(participant);
        else drops.put(participant, count);
    }

    /**
     * Fault injection: send each of the participant's next {@code count} order-entry responses
     * twice. The copy follows the original with the same body (same ExecID) and PossResend (97)=Y,
     * as a venue or gateway recovering from a failure may do; clients must recognise it by ExecID.
     */
    void duplicateNext(String participant, int count) {
        if (count <= 0) duplicates.remove(participant);
        else duplicates.put(participant, count);
    }

    /**
     * Fault injection: the participant's next order-entry response goes out with a MsgSeqNum
     * {@code skip} higher than the one expected, as after messages lost on the way. The client's
     * FIX engine must detect the gap and send a ResendRequest; the venue's engine answers with a
     * SequenceReset-GapFill for the numbers never sent. A client that asks for more than the gap
     * also gets the stored report again with PossDupFlag (43)=Y and must count it once.
     */
    void gapNext(String participant, int skip) {
        if (skip > MAX_GAP) throw new IllegalArgumentException("gapNext must be at most " + MAX_GAP);
        if (skip <= 0) gaps.remove(participant);
        else gaps.put(participant, skip);
    }

    /**
     * Fault injection: the participant's requests that reach the venue are first answered with a
     * pending report, as at venues that acknowledge receipt before acting: Pending New (150=A,
     * 39=A) before an order's acceptance or rejection, Pending Cancel (150=6, 39=6) or Pending
     * Replace (150=E, 39=E) before the answer to a cancel or replace of a working order.
     */
    void pendingStates(String participant, boolean on) {
        if (on) pendingStates.add(participant);
        else pendingStates.remove(participant);
    }

    boolean connected(String participant) {
        return sessions.containsKey(participant);
    }

    /** Fault injection: drops the participant's FIX connection without a Logout, as a network failure would. */
    boolean disconnect(String participant) {
        SessionID sessionId = sessions.get(participant);
        Session session = sessionId == null ? null : Session.lookupSession(sessionId);
        if (session == null) return false;
        try {
            session.disconnect("Disconnected by fault injection", false);
        } catch (java.io.IOException e) {
            log.warn("disconnecting {}: {}", participant, e.getMessage());
        }
        return true;
    }

    /**
     * ExecutionReport (other than a status answer or a pending report), OrderCancelReject or
     * OrderMassCancelReport: the messages drop, duplicate and gap faults count.
     */
    private static boolean orderEntryResponse(Message message) {
        try {
            String type = message.getHeader().getString(MsgType.FIELD);
            return (MsgType.EXECUTION_REPORT.equals(type) && "IA6E".indexOf(message.getChar(150)) < 0)
                || MsgType.ORDER_CANCEL_REJECT.equals(type) || MsgType.ORDER_MASS_CANCEL_REPORT.equals(type);
        } catch (FieldNotFound e) {
            return false;
        }
    }

    /** Uses up one of the participant's injected faults of this kind, if any is left and the message qualifies. */
    private static boolean take(Map<String, Integer> faults, String participant, Message message) {
        if (faults.isEmpty() || !orderEntryResponse(message)) return false;
        boolean[] taken = {false};
        faults.computeIfPresent(participant, (p, left) -> {
            taken[0] = true;
            return left > 1 ? left - 1 : null;
        });
        return taken[0];
    }

    private boolean dropped(String participant, Message message) {
        boolean drop = take(drops, participant, message);
        if (drop) log.info("fault injection: dropped {} to {}", message, participant);
        return drop;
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
            case MsgType.ORDER_CANCEL_REQUEST -> {
                String orig = message.getString(41);
                String clOrdId = message.getString(11);
                live.applyFromFix(new Command.Cancel(participant, orig, clOrdId),
                    venue -> pendingChange(venue, participant, orig, clOrdId, '6'), null);
            }
            case MsgType.ORDER_CANCEL_REPLACE_REQUEST -> replace(message, participant, sessionId);
            case MsgType.ORDER_STATUS_REQUEST -> orderStatus(message, participant, sessionId);
            case MsgType.ORDER_MASS_CANCEL_REQUEST -> massCancel(message, participant, sessionId);
            case MsgType.ORDER_MASS_STATUS_REQUEST -> massStatus(message, participant, sessionId);
            case MsgType.MASS_QUOTE -> {
                if (Fix42.BEGIN_STRING.equals(sessionId.getBeginString())) throw new UnsupportedMessageType();
                massQuote(message, participant, sessionId);
            }
            case MsgType.QUOTE_CANCEL -> {
                if (Fix42.BEGIN_STRING.equals(sessionId.getBeginString())) throw new UnsupportedMessageType();
                quoteCancel(message, participant, sessionId);
            }
            case MsgType.MARKET_DATA_REQUEST -> live.query(venue -> {
                try {
                    marketData.request(message, participant, sessionId, venue);
                } catch (FieldNotFound e) {
                    throw new IllegalArgumentException("MarketDataRequest is missing tag " + e.field, e);
                }
                return null;
            });
            case MsgType.SECURITY_STATUS_REQUEST -> live.query(venue -> {
                try {
                    securityStatus.request(message, participant, sessionId, venue);
                } catch (FieldNotFound e) {
                    throw new IllegalArgumentException("SecurityStatusRequest is missing tag " + e.field, e);
                }
                return null;
            });
            case MsgType.SECURITY_LIST_REQUEST -> securityList(message, participant, sessionId);
            case MsgType.TRADE_CAPTURE_REPORT_REQUEST -> {
                if (Fix42.BEGIN_STRING.equals(sessionId.getBeginString())) throw new UnsupportedMessageType();
                live.query(venue -> {
                    try {
                        tradeCapture.request(message, participant, sessionId, venue);
                    } catch (FieldNotFound e) {
                        throw new IllegalArgumentException("TradeCaptureReportRequest is missing tag " + e.field, e);
                    }
                    return null;
                });
            }
            case MsgType.TRADING_SESSION_STATUS_REQUEST -> live.query(venue -> {
                try {
                    tradingSession.request(message, participant, sessionId, venue);
                } catch (FieldNotFound e) {
                    throw new IllegalArgumentException("TradingSessionStatusRequest is missing tag " + e.field, e);
                }
                return null;
            });
            default -> throw new UnsupportedMessageType();
        }
    }

    /**
     * SecurityListRequest (x), FIX 4.4: SecurityListRequestType (559) 0 for one Symbol or 4 for every
     * instrument, as a snapshot, optionally only those in Currency (15). Answered with one
     * SecurityList (y): SecurityRequestResult (560) 0 and per instrument Symbol, Currency, RoundLot
     * (561, the round lot: the quote unit) and MinTradeVol (562, one lot: the smallest order), with the tick size in the entry's Text
     * (FIX 4.4 has no field for it). No match gets result 2, other request types and subscriptions
     * result 1, with no instruments.
     */
    private void securityList(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String reqId = message.getString(320);
        int type = message.getInt(559);
        String symbol = message.isSetField(55) ? message.getString(55) : null;
        String currency = message.isSetField(15) ? message.getString(15) : null;
        List<limitforge.core.Instrument> instruments = live.query(venue -> venue.config().instruments());
        Message list = new quickfix.fix44.SecurityList();
        list.setString(320, reqId);
        list.setString(322, "SL-" + reqId); // derived from the request, so the same on every run
        String problem = null;
        int result = 0;
        List<limitforge.core.Instrument> chosen = List.of();
        if (message.isSetField(263) && message.getChar(263) != '0') {
            result = 1;
            problem = "Only snapshots (SubscriptionRequestType 0) are supported";
        } else if (type == 4) {
            chosen = instruments.stream().filter(i -> currency == null || currency.equals(i.currency())).toList();
            if (chosen.isEmpty()) result = 2;
        } else if (type == 0) {
            if (symbol == null) {
                result = 1;
                problem = "SecurityListRequestType 0 needs a Symbol";
            } else {
                chosen = instruments.stream().filter(i -> i.symbol().equals(symbol))
                    .filter(i -> currency == null || currency.equals(i.currency())).toList();
                if (chosen.isEmpty()) {
                    result = 2;
                    problem = "No instrument " + symbol + (currency == null ? "" : " in " + currency);
                }
            }
        } else {
            result = 1;
            problem = "Only SecurityListRequestType 0 (symbol) and 4 (all) are supported";
        }
        list.setInt(560, result);
        // FIX 4.4 SecurityList has no Text outside the instrument group: the result code says it all.
        if (problem != null) log.info("SecurityListRequest {} from {}: {}", reqId, participant, problem);
        list.setInt(393, chosen.size());
        list.setBoolean(893, true);
        for (limitforge.core.Instrument instrument : chosen) {
            quickfix.Group entry = new quickfix.fix44.SecurityList.NoRelatedSym();
            entry.setString(55, instrument.symbol());
            if (instrument.currency() != null) entry.setString(15, instrument.currency());
            entry.setString(561, Long.toString(instrument.roundLot()));
            entry.setString(562, Long.toString(instrument.lotSize()));
            entry.setString(58, "tick " + instrument.tickText());
            list.addGroup(entry);
        }
        deliver(participant, sessionId, list);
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
        String maxFloor = message.isSetField(111) ? message.getString(111) : null;
        Boolean postOnly = null; // absent: unchanged, as for MaxFloor
        Boolean midpoint = null;
        boolean nonDisplayed = false;
        if (message.isSetField(18)) {
            postOnly = false;
            midpoint = false;
            for (String value : message.getString(18).trim().split(" +")) {
                if (!value.equals("6") && !value.equals("M") && !value.equals("N")) {
                    sendReplaceReject(sessionId, participant, orig, clOrdId, unsupportedExecInst(value));
                    return;
                }
                postOnly |= value.equals("6");
                midpoint |= value.equals("M");
                nonDisplayed |= value.equals("N");
            }
        }
        Object expiry = expiry(message);
        if (expiry instanceof String problem) {
            sendReplaceReject(sessionId, participant, orig, clOrdId, problem);
            return;
        }
        Expiry expires = (Expiry) expiry;
        Object sessions = extendedHours(message, tif);
        if (sessions instanceof String problem) {
            sendReplaceReject(sessionId, participant, orig, clOrdId, problem);
            return;
        }
        OrderView current = live.query(venue -> venue.order(participant, orig));
        if (current != null) {
            boolean currentOnClose = current.timeInForce() == TimeInForce.AT_THE_CLOSE;
            char currentType = ordType(current.orderType());
            // On-close orders may be written either way: OrdType 5/B, or 1/2 with TimeInForce 7.
            boolean sameType = ordType == null || ordType == currentType
                || (currentOnClose && ordType == (currentType == '1' ? '5' : 'B'));
            String problem = !sameType ? "OrdType(40) cannot be changed by a replace"
                : tif != null && (tif == '5' ? TimeInForce.DAY : tif(tif)) != current.timeInForce()
                    ? "TimeInForce(59) cannot be changed by a replace"
                : sessions != null && (Boolean) sessions != current.extendedHours()
                    ? "Extended-hours eligibility (TradingSessionID(336), or TimeInForce(59) 5) cannot be changed by a replace"
                : maxFloor != null && !java.util.Objects.equals(wholeQuantity(maxFloor),
                    current.displayQty() == null ? 0L : current.displayQty()) ? "MaxFloor(111) cannot be changed by a replace"
                : postOnly != null && (postOnly != current.postOnly()
                    || midpoint != (current.orderType() == OrderType.MIDPOINT_PEG)
                    // N with M says again that a peg is not displayed.
                    || (nonDisplayed && !midpoint) != current.hidden()) ? "ExecInst(18) cannot be changed by a replace"
                // Resending the same expiry is fine, including ExpireDate alone for an order with an ExpireTime.
                : expires != null && !(java.util.Objects.equals(expires.day(), current.expireDay())
                    && (expires.time() == null || expires.time().equals(current.expireTime())))
                    ? "ExpireTime(126) and ExpireDate(432) cannot be changed by a replace"
                : null;
            if (problem != null) {
                sendReplaceReject(sessionId, participant, orig, clOrdId, problem);
                return;
            }
        }
        BigDecimal stopPrice = message.isSetField(99) ? new BigDecimal(message.getString(99)) : null;
        live.applyFromFix(new Command.Amend(participant, orig, clOrdId, quantity, price, stopPrice),
            venue -> pendingChange(venue, participant, orig, clOrdId, 'E'), null);
    }

    /**
     * OrderStatusRequest (H) → ExecutionReport with ExecType I (order status), echoing OrdStatusReqID
     * (790). Looks the order up by OrderID (37) if given, otherwise by any ClOrdID it has had; an
     * unknown order gets OrdStatus 8 (rejected). Read-only, so not recorded in the journal.
     */
    private void orderStatus(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String clOrdId = message.getString(11);
        String orderIdText = message.isSetField(37) ? message.getString(37) : null;
        String reqId = message.isSetField(790) ? message.getString(790) : null;
        String symbol = message.isSetField(55) ? message.getString(55) : null;
        char side = message.isSetField(54) ? message.getChar(54) : '1';
        live.query(venue -> {
            OrderView order = null;
            if (orderIdText != null) {
                try {
                    OrderView byId = venue.order(Long.parseLong(orderIdText));
                    if (byId != null && byId.participant().equals(participant)) order = byId;
                } catch (NumberFormatException e) {
                    // not an OrderID this venue issued; fall back to the ClOrdID
                }
            }
            if (order == null) order = venue.order(participant, clOrdId);
            Message er;
            if (order == null) {
                er = report("NONE", clOrdId, null, 'I', '8', symbol, side == '1' ? Side.BUY : Side.SELL, 0, 0,
                    BigDecimal.ZERO, venue.now());
                if (side == '5' || side == '6') er.setChar(54, side); // echo a short sale marking as sent
                er.setString(58, "Unknown order " + (orderIdText != null ? orderIdText : clOrdId));
            } else {
                er = executionReport(order, 'I', order.clOrdId(), null, venue.now());
            }
            if (reqId != null) er.setString(790, reqId);
            deliver(participant, sessionId, er);
            return null;
        });
    }

    /**
     * OrderMassStatusRequest (AF, FIX 4.4): one ExecutionReport with ExecType I per working order of
     * the sender, all of them (MassStatusReqType 585=7) or those in one instrument (585=1),
     * optionally on one side (54), in order of entry. Each carries MassStatusReqID (584),
     * TotNumReports (911) and LastRptRequested (912), Y on the last. With no working order the
     * answer is a single report with OrderID NONE and TotNumReports 0. Other request types get a
     * BusinessMessageReject.
     */
    private void massStatus(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String reqId = message.getString(584);
        char type = message.getChar(585);
        String symbol = message.isSetField(55) ? message.getString(55) : null;
        Side side = !message.isSetField(54) ? null : message.getChar(54) == '1' ? Side.BUY
            : message.getChar(54) == '2' ? Side.SELL : null; // 5 and 6 would mean only short sales: not supported
        String problem = type != '1' && type != '7' ? "MassStatusReqType(585) must be 1 (one instrument) or 7 (all orders)"
            : type == '1' && symbol == null ? "MassStatusReqType(585)=1 needs Symbol(55)"
            : message.isSetField(54) && side == null ? "Side(54) must be 1 or 2"
            : null;
        // BusinessRejectReason: 5 conditionally required field missing, 0 other (a value we do not support).
        if (problem != null) {
            massStatusReject(participant, sessionId, reqId, type == '1' && symbol == null ? 5 : 0, problem);
            return;
        }
        String scope = type == '1' ? symbol : null;
        live.query(venue -> {
            if (scope != null && !venue.symbols().contains(scope)) {
                massStatusReject(participant, sessionId, reqId, 2, "Unknown symbol " + scope); // 2 unknown security
                return null;
            }
            List<OrderView> working = new ArrayList<>();
            for (OrderView order : venue.orders()) {
                if (order.participant().equals(participant) && !order.status().isDone()
                    && (scope == null || order.symbol().equals(scope)) && (side == null || order.side() == side)) {
                    working.add(order);
                }
            }
            if (working.isEmpty()) {
                Message none = report("NONE", null, null, 'I', '0', scope, side, 0, 0, BigDecimal.ZERO, venue.now());
                none.setString(584, reqId);
                none.setInt(911, 0);
                none.setBoolean(912, true);
                none.setString(58, "No working orders");
                deliver(participant, sessionId, none);
                return null;
            }
            for (int i = 0; i < working.size(); i++) {
                OrderView order = working.get(i);
                Message er = executionReport(order, 'I', order.clOrdId(), null, venue.now());
                er.setString(584, reqId);
                er.setInt(911, working.size());
                er.setBoolean(912, i == working.size() - 1);
                deliver(participant, sessionId, er);
            }
            return null;
        });
    }

    private void massStatusReject(String participant, SessionID sessionId, String reqId, int reason, String text) {
        Message reject = new quickfix.fix44.BusinessMessageReject();
        reject.setString(372, MsgType.ORDER_MASS_STATUS_REQUEST);
        reject.setString(379, reqId);
        reject.setInt(380, reason);
        reject.setString(58, text);
        deliver(participant, sessionId, reject);
    }

    /**
     * OrderMassCancelRequest (q) for all of the sender's orders (MassCancelRequestType 530=7) or all
     * in one instrument (530=1), optionally on one side (54). Each cancelled order gets its own
     * ExecutionReport, followed by one OrderMassCancelReport (r) with TotalAffectedOrders (533).
     */
    private void massCancel(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String clOrdId = message.getString(11);
        char type = message.getChar(530);
        String symbol = message.isSetField(55) ? message.getString(55) : null;
        Side side = !message.isSetField(54) ? null : message.getChar(54) == '1' ? Side.BUY
            : message.getChar(54) == '2' ? Side.SELL : null; // 5 and 6 would mean only short sales: not supported
        String problem = null;
        String rejectReason = "0"; // 0 = mass cancel not supported
        if (type != '1' && type != '7') {
            problem = "MassCancelRequestType(530) must be 1 (by instrument) or 7 (all orders)";
        } else if (type == '1' && symbol == null) {
            problem = "MassCancelRequestType(530)=1 needs Symbol(55)";
            rejectReason = "1"; // invalid or unknown security
        } else if (type == '1' && !live.query(venue -> venue.symbols().contains(symbol))) {
            problem = "Unknown symbol " + symbol;
            rejectReason = "1"; // invalid or unknown security
        } else if (message.isSetField(54) && side == null) {
            // 0 rather than 99 (other): QuickFIX/J's FIX 4.4 dictionary types 532 as CHAR, so validating
            // clients reject 99.
            problem = "Side(54) must be 1 or 2";
        }
        if (problem != null) {
            sendMassCancelReport(participant, sessionId, clOrdId, type, '0', rejectReason, 0, symbol, side, problem);
            return;
        }
        String scope = type == '1' ? symbol : null;
        live.applyFromFix(new Command.CancelAll(participant, CancelReason.MASS_CANCEL, scope, side), (venue, events) -> {
            int affected = 0;
            for (Event event : events) {
                if (event instanceof Event.OrderCancelled c && c.reason() == CancelReason.MASS_CANCEL) affected++;
            }
            sendMassCancelReport(participant, sessionId, clOrdId, type, type, null, affected, scope, side, null);
        });
    }

    private void sendMassCancelReport(String participant, SessionID sessionId, String clOrdId, char type, char response,
                                      String rejectReason, int affected, String symbol, Side side, String text) {
        Message report = new quickfix.fix44.OrderMassCancelReport();
        report.setString(11, clOrdId);
        report.setString(37, "MC" + execIds.incrementAndGet());
        report.setChar(530, type);
        report.setChar(531, response);
        if (rejectReason != null) report.setString(532, rejectReason);
        report.setInt(533, affected);
        if (symbol != null) report.setString(55, symbol);
        if (side != null) report.setChar(54, side == Side.SELL ? '2' : '1');
        if (text != null) report.setString(58, text);
        deliver(participant, sessionId, report);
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
        Side side = sideCode == '1' ? Side.BUY : sideCode == '2' || sideCode == '5' || sideCode == '6' ? Side.SELL : null;
        // Side 5 sell short, 6 sell short exempt (Regulation SHO marking).
        ShortSale shortSale = sideCode == '5' ? ShortSale.SHORT : sideCode == '6' ? ShortSale.SHORT_EXEMPT : null;
        // OrdType 5 (market on close) and B (limit on close) are the FIX 4.2 way to send at-the-close orders.
        boolean onClose = ordType == '5' || ordType == 'B';
        OrderType type = ordType == '1' || ordType == '5' ? OrderType.MARKET
            : ordType == '2' || ordType == 'B' ? OrderType.LIMIT
            : ordType == '3' ? OrderType.STOP : ordType == '4' ? OrderType.STOP_LIMIT
            : ordType == 'P' ? OrderType.MIDPOINT_PEG : null; // pegged: ExecInst must say midpoint
        Character tifCode = message.isSetField(59) ? message.getChar(59) : null;
        // TimeInForce 5 (GTX) is a DAY order eligible for extended hours, as at Nasdaq and Cboe.
        TimeInForce tif = onClose ? TimeInForce.AT_THE_CLOSE
            : tifCode == null || tifCode == '5' ? TimeInForce.DAY : tif(tifCode);
        Long quantity = wholeQuantity(message.getString(38));
        if (side == null || type == null || tif == null || quantity == null) {
            String problem = side == null ? "Side(54) must be 1 (buy), 2 (sell), 5 (sell short) or 6 (sell short exempt)"
                : type == null ? "OrdType(40) must be 1 (market), 2 (limit), 3 (stop), 4 (stop limit), 5 (market on close), "
                    + "B (limit on close) or P (pegged, with ExecInst M)"
                : tif == null ? "TimeInForce(59) must be 0, 1, 2, 3, 4, 5, 6 or 7"
                : "OrderQty(38) must be a whole number";
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, problem);
            return;
        }
        // A midpoint peg's Price is its optional limit.
        BigDecimal price = (type.hasLimit() || type == OrderType.MIDPOINT_PEG) && message.isSetField(44)
            ? new BigDecimal(message.getString(44)) : null;
        // StopPx (99) goes to the venue as sent: on an order that is not a stop it is rejected, not ignored.
        BigDecimal stopPrice = message.isSetField(99) ? new BigDecimal(message.getString(99)) : null;
        Long maxFloor = message.isSetField(111) ? wholeQuantity(message.getString(111)) : Long.valueOf(0);
        if (maxFloor == null) {
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, "MaxFloor(111) must be a whole number");
            return;
        }
        Long minQty = message.isSetField(110) ? wholeQuantity(message.getString(110)) : Long.valueOf(0);
        if (minQty == null) {
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, "MinQty(110) must be a whole number");
            return;
        }
        boolean postOnly = false;
        boolean midpoint = false;
        boolean nonDisplayed = false;
        if (message.isSetField(18)) {
            // ExecInst is a list of values; 6 (participate don't initiate), M (mid-price peg) and N
            // (non-displayed, as on NYSE Pillar) are supported.
            for (String value : message.getString(18).trim().split(" +")) {
                if (!value.equals("6") && !value.equals("M") && !value.equals("N")) {
                    sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, unsupportedExecInst(value));
                    return;
                }
                postOnly |= value.equals("6");
                midpoint |= value.equals("M");
                nonDisplayed |= value.equals("N");
            }
        }
        for (int tag : new int[] {211, 835, 836, 837, 838, 840}) {
            // PegInstructions (offset, move, limit and scope types): a midpoint peg takes none of them.
            if (message.isSetField(tag)) {
                sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode,
                    "Peg instruction field " + tag + " is not supported; a midpoint peg has no offset or other instructions");
                return;
            }
        }
        if (midpoint != (type == OrderType.MIDPOINT_PEG)) {
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, midpoint
                ? "ExecInst(18) M (mid-price peg) needs OrdType(40) P (pegged)"
                : "OrdType(40) P (pegged) needs ExecInst(18) M: only midpoint pegs are supported, not primary or market pegs");
            return;
        }
        Object expiry = expiry(message);
        if (expiry instanceof String problem) {
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, problem);
            return;
        }
        Expiry expires = (Expiry) expiry;
        // GTX on an on-close order (OrdType 5 or B) is an extended-hours at-the-close order: the venue rejects it.
        Object sessions = extendedHours(message, tifCode);
        if (sessions instanceof String problem) {
            sendGatewayReject(sessionId, participant, clOrdId, symbol, sideCode, problem);
            return;
        }
        NewOrder order = new NewOrder(participant, clOrdId, symbol, side, type, tif, quantity, price, null,
            maxFloor, expires == null ? null : expires.time(), stopPrice, expires == null ? null : expires.day(), minQty,
            postOnly, shortSale, nonDisplayed && !midpoint) // a midpoint peg is never displayed anyway
            .withExtendedHours(Boolean.TRUE.equals(sessions));
        live.applyFromFix(new Command.Submit(order), venue -> {
            submitting = order;
            pendingNew = pendingStates.contains(participant) ? order : null;
        }, null);
    }

    /** A GTD order's expiry from ExpireTime (126) or ExpireDate (432): trading day and time of day. */
    private record Expiry(Integer day, java.time.LocalTime time) {
    }

    /**
     * The expiry the message asks for, or null if it names none. ExpireTime is a UTC timestamp whose
     * date picks the trading day; ExpireDate means the end of that day's session. Both dates must be
     * trading dates of the venue's calendar. Returns a problem text in place of an expiry when the
     * fields cannot be used.
     */
    private Object expiry(Message message) throws FieldNotFound {
        limitforge.core.TradingCalendar calendar = options.venue.calendar();
        Expiry fromTime = null;
        if (message.isSetField(126)) {
            LocalDateTime time = message.getUtcTimeStamp(126);
            String problem = notATradingDate("ExpireTime(126)", time.toLocalDate(), calendar);
            if (problem != null) return problem;
            fromTime = new Expiry(calendar.day(time.toLocalDate()), time.toLocalTime());
        }
        if (!message.isSetField(432)) return fromTime;
        LocalDate date;
        try {
            date = LocalDate.parse(message.getString(432), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        } catch (java.time.format.DateTimeParseException e) {
            return "ExpireDate(432) must be a date written YYYYMMDD";
        }
        String problem = notATradingDate("ExpireDate(432)", date, calendar);
        if (problem != null) return problem;
        int day = calendar.day(date);
        if (fromTime != null && fromTime.day() != day) return "ExpireDate(432) and ExpireTime(126) name different days";
        return fromTime != null ? fromTime : new Expiry(day, null);
    }

    private static String notATradingDate(String field, LocalDate date, limitforge.core.TradingCalendar calendar) {
        if (date.isBefore(calendar.firstDate())) return field + " is before the first trading day, " + calendar.firstDate();
        if (!calendar.isTradingDate(date)) {
            return field + " " + date + " is a " + (calendar.holidays().contains(date) ? "holiday"
                : date.getDayOfWeek().toString().toLowerCase()) + ", not a trading day";
        }
        return null;
    }

    private static Long wholeQuantity(String text) {
        try {
            BigDecimal value = new BigDecimal(text);
            return value.stripTrailingZeros().scale() <= 0 ? value.longValueExact() : null;
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    /**
     * Whether an order is eligible for the extended-hours sessions: TimeInForce (59) 5 (GTX, as at
     * Nasdaq and Cboe), or TradingSessionID (336) in NoTradingSessions (386), with NYSE Pillar's
     * values: 2 core (regular hours only) or 6 early, core and late. Returns TRUE or FALSE, null if
     * the order says nothing (regular hours only), or the problem as a String.
     */
    private static Object extendedHours(Message message, Character tifCode) throws FieldNotFound {
        List<String> ids = new ArrayList<>();
        if (message.isSetField(386)) {
            for (Group group : message.getGroups(386)) if (group.isSetField(336)) ids.add(group.getString(336));
        }
        if (ids.size() > 1) {
            return "Only one TradingSessionID(336) may be given: 2 (core) or 6 (early, core and late)";
        }
        Boolean extended = null;
        if (!ids.isEmpty()) {
            extended = switch (ids.get(0)) {
                case "2" -> false;
                case "6" -> true;
                default -> null;
            };
            if (extended == null) {
                return "TradingSessionID(336) must be 2 (core) or 6 (early, core and late): an order trades in both the"
                    + " pre-market and post-market sessions, or in neither";
            }
        }
        if (tifCode != null && tifCode == '5') {
            if (Boolean.FALSE.equals(extended)) {
                return "TimeInForce(59) 5 (GTX) is eligible for extended hours, but TradingSessionID(336) 2 says core only";
            }
            return true;
        }
        return extended;
    }

    private static TimeInForce tif(char code) {
        return switch (code) {
            case '0' -> TimeInForce.DAY;
            case '1' -> TimeInForce.GTC;
            case '2' -> TimeInForce.AT_THE_OPEN;
            case '3' -> TimeInForce.IOC;
            case '4' -> TimeInForce.FOK;
            case '6' -> TimeInForce.GTD;
            case '7' -> TimeInForce.AT_THE_CLOSE;
            default -> null;
        };
    }

    // ------------------------------------------------------------------ events → FIX (event-loop thread)

    /** Date of the venue's current trading day, for FIX timestamps. Event-loop thread. */
    LocalDate tradeDate() {
        return options.venue.calendar().date(day);
    }

    /** Date of trading day {@code tradingDay}. */
    LocalDate dateOf(int tradingDay) {
        return options.venue.calendar().date(tradingDay);
    }

    void onEvent(Event event, Venue venue) {
        if (event instanceof Event.DayStarted started) day = started.day();
        marketData.onEvent(event);
        securityStatus.onEvent(event, venue);
        if (pendingNew != null && (event instanceof Event.OrderAccepted || event instanceof Event.OrderRejected)) {
            NewOrder order = pendingNew;
            pendingNew = null;
            if (order.participant().equals(participantOf(event)) && order.clOrdId().equals(clOrdIdOf(event))) {
                send(order.participant(), pendingNewReport(order, event));
            }
        }
        // A mass quote or quote cancel is answered as a whole (MassQuoteAcknowledgement), not order by order.
        // Drop copy sessions still get these reports: they follow every order, quote sides included.
        String quoting = venue.quoting();
        if (quoting != null && quoting.equals(participantOf(event)) && answeredByQuoteAck(event)) {
            Message copy = options.dropCopies.isEmpty() ? null : toFix(event, venue);
            if (copy != null) dropCopies(quoting, copy);
            return;
        }
        Message message = toFix(event, venue);
        if (message == null) return;
        send(participantOf(event), message);
    }

    private static boolean answeredByQuoteAck(Event event) {
        return event instanceof Event.OrderAccepted || event instanceof Event.OrderReplaced
            || event instanceof Event.OrderRejected || event instanceof Event.CancelRejected
            || event instanceof Event.OrderCancelled c && (c.reason() == CancelReason.REQUESTED
                || c.reason() == CancelReason.MASS_CANCEL || c.reason() == CancelReason.CANCEL_ON_DISCONNECT);
    }

    // ------------------------------------------------------------------ quotes

    /**
     * MassQuote (i), FIX 4.4: QuoteID (117), QuoteResponseLevel (301, default 0), and quote sets
     * (296: QuoteSetID 302) of entries (295: QuoteEntryID 299, Symbol, BidPx 132, BidSize 134,
     * OfferPx 133, OfferSize 135). Each entry sets the participant's quote in its instrument; see
     * {@link Venue#quote}. Answered by MassQuoteAcknowledgement (b) as QuoteResponseLevel asks: 0 none,
     * 1 only if an entry was rejected (listing those), 2 always (every entry). Fills are
     * ExecutionReports for orders whose ClOrdID is {@code <QuoteID>:<QuoteSetID>:<QuoteEntryID>:B} (or
     * {@code :S}): QuoteEntryIDs need only be unique within their set. An entry without BidSize or
     * OfferSize takes DefBidSize (293) or DefOfferSize (294) if given. MMProtectionReset (9773) Y
     * first lifts the participant's tripped market maker protection.
     */
    private void massQuote(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String quoteId = message.getString(117);
        int level = message.isSetField(301) ? message.getInt(301) : 0;
        String defBid = message.isSetField(293) ? message.getString(293) : null;
        String defOffer = message.isSetField(294) ? message.getString(294) : null;
        List<QuoteEntry> entries = new ArrayList<>();
        List<Group> sent = new ArrayList<>();
        List<String> setIds = new ArrayList<>();
        List<String> entryIds = new ArrayList<>();
        for (int s = 1; s <= message.getGroupCount(296); s++) {
            Group set = message.getGroup(s, 296);
            String setId = set.getString(302);
            for (int e = 1; e <= set.getGroupCount(295); e++) {
                Group entry = set.getGroup(e, 295);
                if (!entry.isSetField(134) && defBid != null && entry.isSetField(132)) entry.setString(134, defBid);
                if (!entry.isSetField(135) && defOffer != null && entry.isSetField(133)) entry.setString(135, defOffer);
                entries.add(new QuoteEntry(entry.isSetField(55) ? entry.getString(55) : null, setId + ":" + entry.getString(299),
                    entry.isSetField(132) ? new BigDecimal(entry.getString(132)) : null, quoteSize(entry, 134),
                    entry.isSetField(133) ? new BigDecimal(entry.getString(133)) : null, quoteSize(entry, 135)));
                sent.add(entry);
                setIds.add(setId);
                entryIds.add(entry.getString(299));
            }
        }
        // MMProtectionReset (9773, CME): Y lifts tripped market maker protection before the quotes.
        boolean reset = message.isSetField(9773) && "Y".equals(message.getString(9773));
        live.applyFromFix(new Command.Quote(participant, quoteId, entries, reset), (venue, events) -> {
            for (Event event : events) {
                if (!(event instanceof Event.QuoteAcknowledged ack) || !ack.participant().equals(participant)) continue;
                Message reply = massQuoteAck(ack, sent, setIds, entryIds, level);
                if (reply != null) deliver(participant, sessionId, reply);
            }
        });
    }

    /** A size that is not a whole number goes to the venue as -1, which rejects the entry. */
    private static Long quoteSize(Group entry, int tag) throws FieldNotFound {
        if (!entry.isSetField(tag)) return null;
        Long size = wholeQuantity(entry.getString(tag));
        return size == null ? Long.valueOf(-1) : size;
    }

    /** Echoes each entry as sent (sizes as written, even if not whole numbers). */
    private Message massQuoteAck(Event.QuoteAcknowledged ack, List<Group> sent, List<String> setIds, List<String> entryIds,
                                 int level) {
        List<QuoteResult> results = ack.entries();
        boolean anyRejected = results.stream().anyMatch(result -> !result.accepted());
        if (level != 1 && level != 2 || level == 1 && !anyRejected) return null;
        boolean allRejected = !results.isEmpty() && results.stream().noneMatch(QuoteResult::accepted);
        quickfix.fix44.MassQuoteAcknowledgement reply = new quickfix.fix44.MassQuoteAcknowledgement();
        reply.setString(117, ack.quoteId());
        reply.setInt(297, allRejected ? 5 : 0); // QuoteStatus: accepted (entries may still be rejected) or rejected
        if (allRejected) reply.setInt(300, quoteRejectReason(results.get(0).code()));
        reply.setInt(301, level);
        Map<String, List<Integer>> bySet = new LinkedHashMap<>();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < results.size(); i++) {
            QuoteResult result = results.get(i);
            if (!result.accepted()) {
                if (text.length() > 0) text.append("; ");
                text.append(entryIds.get(i)).append(": ").append(result.text());
            }
            if (level == 2 || !result.accepted()) bySet.computeIfAbsent(setIds.get(i), id -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<Integer>> set : bySet.entrySet()) {
            quickfix.fix44.MassQuoteAcknowledgement.NoQuoteSets group = new quickfix.fix44.MassQuoteAcknowledgement.NoQuoteSets();
            group.setString(302, set.getKey());
            group.setInt(304, set.getValue().size());
            for (int i : set.getValue()) {
                Group entry = sent.get(i);
                QuoteResult result = results.get(i);
                quickfix.fix44.MassQuoteAcknowledgement.NoQuoteSets.NoQuoteEntries e =
                    new quickfix.fix44.MassQuoteAcknowledgement.NoQuoteSets.NoQuoteEntries();
                for (int tag : new int[] {299, 55, 132, 133, 134, 135}) {
                    try {
                        if (entry.isSetField(tag)) e.setString(tag, entry.getString(tag));
                    } catch (FieldNotFound impossible) {
                        throw new IllegalStateException(impossible);
                    }
                }
                if (!result.accepted()) e.setInt(368, quoteRejectReason(result.code()));
                group.addGroup(e);
            }
            reply.addGroup(group);
        }
        if (text.length() > 0) reply.setString(58, text.toString());
        return reply;
    }

    /**
     * QuoteRejectReason (300) / QuoteEntryRejectReason (368). FIX 4.4 has no "other" for entries, so
     * anything without a closer value is 8 (invalid price); Text (58) says what it was.
     */
    static int quoteRejectReason(RejectCode code) {
        return switch (code) {
            case UNKNOWN_SYMBOL -> 1;
            case MARKET_CLOSED, TIF_NOT_ALLOWED_IN_PHASE -> 2;
            case EXCEEDS_MAX_QUANTITY, EXCEEDS_MAX_NOTIONAL, CREDIT_LIMIT, THROTTLED, QUOTE_PROTECTION -> 3;
            case TOO_LATE -> 4;
            case UNKNOWN_ORDER -> 5;
            case DUPLICATE_CLORDID, DUPLICATE_ORDER -> 6;
            case CROSSED_QUOTE -> 7;
            case UNKNOWN_PARTICIPANT, RESTRICTED_SYMBOL, BLOCKED, CURRENCY_NOT_PERMITTED, INSUFFICIENT_POSITION -> 9;
            default -> 8;
        };
    }

    /**
     * QuoteCancel (Z), FIX 4.4: QuoteCancelType (298) 1 withdraws the participant's quotes in the
     * instruments listed (NoQuoteEntries 295, Symbol), 4 all of them. Always acknowledged with a
     * MassQuoteAcknowledgement: QuoteStatus 1 (cancelled for symbol) or 4 (cancelled all) with the
     * number of quote sides withdrawn in Text, or 5 (rejected) with QuoteRejectReason.
     */
    private void quoteCancel(Message message, String participant, SessionID sessionId) throws FieldNotFound {
        String quoteId = message.getString(117);
        int type = message.getInt(298);
        List<String> symbols = new ArrayList<>();
        String problem = null;
        int reason = 99;
        if (type == 1) {
            for (int i = 1; i <= message.getGroupCount(295); i++) symbols.add(message.getGroup(i, 295).getString(55));
            List<String> known = live.symbols();
            String unknown = symbols.stream().filter(symbol -> !known.contains(symbol)).findFirst().orElse(null);
            if (symbols.isEmpty()) {
                problem = "QuoteCancelType(298)=1 needs the instruments in NoQuoteEntries(295)";
            } else if (unknown != null) {
                problem = "Unknown symbol " + unknown;
                reason = 1;
            }
        } else if (type != 4) {
            problem = "QuoteCancelType(298) must be 1 (by symbol) or 4 (all quotes)";
        }
        if (problem != null) {
            deliver(participant, sessionId, quoteCancelAck(quoteId, 5, reason, problem));
            return;
        }
        live.applyFromFix(new Command.CancelQuotes(participant, symbols, null), (venue, events) -> {
            int withdrawn = 0;
            for (Event event : events) {
                if (event instanceof Event.OrderCancelled c && c.reason() == CancelReason.MASS_CANCEL
                    && c.participant().equals(participant) && venue.isQuote(c.orderId())) {
                    withdrawn++;
                }
            }
            deliver(participant, sessionId, quoteCancelAck(quoteId, type == 4 ? 4 : 1, null,
                withdrawn + (withdrawn == 1 ? " quote side" : " quote sides") + " cancelled"));
        });
    }

    private static Message quoteCancelAck(String quoteId, int status, Integer reason, String text) {
        quickfix.fix44.MassQuoteAcknowledgement ack = new quickfix.fix44.MassQuoteAcknowledgement();
        ack.setString(117, quoteId);
        ack.setInt(297, status);
        if (reason != null) ack.setInt(300, reason);
        ack.setString(58, text);
        return ack;
    }

    /** Event-loop thread: the venue-wide session or the trading day changed. */
    void sessionChanged(Venue venue) {
        tradingSession.sessionChanged(venue);
    }

    /** Event-loop thread: a FIX command has been applied, or failed. */
    void commandDone() {
        pendingNew = null;
        submitting = null;
    }

    /** Sends to the participant's session, if connected, and copies to drop copy sessions. Event-loop thread. */
    private void send(String participant, Message message) {
        // Copies are made before the original is queued: sending converts a message in place for FIX 4.2.
        if (!options.dropCopies.isEmpty()) dropCopies(participant, message);
        SessionID sessionId = sessions.get(participant);
        if (sessionId == null) return;
        deliver(participant, sessionId, message);
    }

    private static String clOrdIdOf(Event event) {
        if (event instanceof Event.OrderAccepted e) return e.clOrdId();
        if (event instanceof Event.OrderRejected e) return e.clOrdId();
        return null;
    }

    /** Pending New: the order as received, nothing done yet. OrderID is NONE for an order the venue rejects. */
    private Message pendingNewReport(NewOrder order, Event event) {
        String orderId = event instanceof Event.OrderAccepted accepted ? Long.toString(accepted.orderId()) : "NONE";
        Message er = report(orderId, order.clOrdId(), null, 'A', 'A', order.symbol(), order.side(), 0, order.quantity(),
            BigDecimal.ZERO, event);
        describe(er, order.quantity(), order.displayQty(), order.orderType(), order.price(), order.stopPrice(),
            order.timeInForce(), order.expireDay(),
            order.expireTime());
        if (order.minQty() != 0) er.setString(110, Long.toString(order.minQty()));
        String execInst = execInst(order.postOnly(), order.orderType() == OrderType.MIDPOINT_PEG, order.hidden());
        if (execInst != null) er.setString(18, execInst);
        if (order.shortSale() != null) er.setChar(54, sideCode(order.shortSale()));
        if (order.extendedHours()) er.setString(336, EXTENDED_SESSIONS);
        return er;
    }

    /**
     * Pending Cancel or Pending Replace before the venue acts on a cancel or replace of a working
     * order: the order as it stands, with the request's ClOrdID. Event-loop thread.
     */
    private void pendingChange(Venue venue, String participant, String origClOrdId, String clOrdId, char state) {
        if (!pendingStates.contains(participant)) return;
        OrderView order = venue.order(participant, origClOrdId);
        if (order == null || order.status().isDone()) return;
        Message er = executionReport(order, state, clOrdId, origClOrdId, venue.now());
        er.setChar(39, state);
        send(participant, er);
    }

    /**
     * Copies an execution report to the drop copy sessions that cover its owner, whether or not the
     * owner is connected: CopyMsgIndicator (797)=Y and the owner in OnBehalfOfCompID (115).
     */
    private void dropCopies(String participant, Message message) {
        try {
            if (!MsgType.EXECUTION_REPORT.equals(message.getHeader().getString(MsgType.FIELD))) return;
        } catch (FieldNotFound e) {
            return;
        }
        options.dropCopies.forEach((session, covered) -> {
            if (session.equals(participant) || !(covered.isEmpty() || covered.contains(participant))) return;
            SessionID sessionId = sessions.get(session);
            if (sessionId == null) return;
            Message copy = (Message) message.clone();
            copy.getHeader().setString(115, participant);
            copy.setBoolean(797, true);
            // Injected faults (dropNext, duplicateNext) are about the session's own orders; only the delay applies to copies.
            enqueue(session, sessionId, copy, null);
        });
    }

    /** Event-loop thread: publishes market data for whatever the last command changed. */
    void flushMarketData(Venue venue) {
        marketData.flush(venue);
    }

    /** Event-loop thread. */
    void marketDataDisconnected(String participant) {
        marketData.disconnected(participant);
        securityStatus.disconnected(participant);
        tradingSession.disconnected(participant);
    }

    /** Event-loop thread: the venue was reset; subscribers get a fresh snapshot. */
    void marketDataReset(Venue venue) {
        resets++;
        day = venue.day();
        marketData.reset();
        marketData.flush(venue);
        securityStatus.reset(venue);
        tradingSession.reset(venue);
    }

    /**
     * Sends after the participant's configured delay, never ahead of a message queued earlier for
     * the same participant: lowering the delay must not reorder the stream. Messages wait in a FIFO
     * per participant and are only ever sent from its head.
     */
    void deliver(String participant, SessionID sessionId, Message message) {
        if (dropped(participant, message)) return;
        Message copy = null;
        if (take(duplicates, participant, message)) {
            copy = (Message) message.clone();
            copy.getHeader().setBoolean(97, true); // PossResend
            log.info("fault injection: duplicated {} to {}", message, participant);
        }
        int gap = orderEntryResponse(message) ? java.util.Objects.requireNonNullElse(gaps.remove(participant), 0) : 0;
        if (gap > 0) log.info("fault injection: skipping {} sequence numbers before {} to {}", gap, message, participant);
        enqueue(participant, sessionId, message, copy, gap);
    }

    /** Queues a message (and its injected duplicate, if any) behind the participant's earlier messages. */
    private void enqueue(String participant, SessionID sessionId, Message message, Message copy) {
        enqueue(participant, sessionId, message, copy, 0);
    }

    private void enqueue(String participant, SessionID sessionId, Message message, Message copy, int gap) {
        long delay = TimeUnit.MILLISECONDS.toNanos(ackDelays.getOrDefault(participant, 0L));
        synchronized (pending) {
            java.util.ArrayDeque<Pending> queue = pending.computeIfAbsent(participant, p -> new java.util.ArrayDeque<>());
            long due = System.nanoTime() + delay;
            if (!queue.isEmpty() && queue.peekLast().due() > due) due = queue.peekLast().due();
            queue.addLast(new Pending(due, sessionId, message, gap));
            if (copy != null) queue.addLast(new Pending(due, sessionId, copy, 0));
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
        for (Pending item : ready) {
            if (item.gap() > 0) skipSequenceNumbers(item.sessionId(), item.gap());
            send(item.message(), item.sessionId());
        }
    }

    /** The largest sequence gap a fault may open: enough for any test, far from overflowing. */
    static final int MAX_GAP = 1_000_000;

    private record Pending(long due, SessionID sessionId, Message message, int gap) {
    }

    private static void skipSequenceNumbers(SessionID sessionId, int skip) {
        Session session = Session.lookupSession(sessionId);
        if (session == null) return;
        // QuickFIX/J numbers and sends a message under the session state's sender lock (heartbeats
        // come from its timer thread), so the skip takes the same lock to stay a whole gap.
        quickfix.SessionState state = senderState(session);
        if (state != null) state.lockSenderMsgSeqNum();
        try {
            int next = session.getStore().getNextSenderMsgSeqNum();
            session.setNextSenderMsgSeqNum((int) Math.min(Integer.MAX_VALUE, (long) next + skip));
        } catch (java.io.IOException e) {
            log.warn("cannot skip sequence numbers on {}: {}", sessionId, e.getMessage());
        } finally {
            if (state != null) state.unlockSenderMsgSeqNum();
        }
    }

    private static quickfix.SessionState senderState(Session session) {
        try {
            java.lang.reflect.Field field = Session.class.getDeclaredField("state");
            field.setAccessible(true);
            return (quickfix.SessionState) field.get(session);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private void send(Message message, SessionID sessionId) {
        try {
            if (Fix42.BEGIN_STRING.equals(sessionId.getBeginString())) message = Fix42.adapt(message);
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
        if (event instanceof Event.OrderTriggered e) return e.participant();
        if (event instanceof Event.OrderRepriced e) return e.participant();
        if (event instanceof Event.FillBusted e) return e.participant();
        if (event instanceof Event.FillCorrected e) return e.participant();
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
            NewOrder sent = submitting;
            if (sent != null && sent.shortSale() != null && sent.clOrdId().equals(e.clOrdId())
                && sent.participant().equals(e.participant())) {
                er.setChar(54, sideCode(sent.shortSale()));
            }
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
            er.setString(17, fillExecId(e.tradeId(), e.side())); // so a later trade cancel can refer to it
            return er;
        }
        if (event instanceof Event.FillBusted e) {
            // Trade cancel (FIX 4.4 Vol 4 App D J.1): ExecRefID names the busted fill; LastQty and LastPx are 0.
            Message er = executionReport(venue.order(e.orderId()), 'H', e.clOrdId(), null, event);
            er.setString(19, fillExecId(e.tradeId(), e.side()));
            er.setString(31, "0");
            er.setString(32, "0");
            er.setString(151, Long.toString(e.leavesQty()));
            er.setString(14, Long.toString(e.cumQty()));
            er.setString(6, e.avgPrice() == null ? "0" : e.avgPrice().toPlainString());
            er.setChar(39, status(e.status()));
            er.setString(527, "T" + e.tradeId());
            er.setString(58, "TRADE BUSTED: " + e.quantity() + " @ " + e.price().toPlainString() + " (trade " + e.tradeId() + ")");
            return er;
        }
        if (event instanceof Event.FillCorrected e) {
            // Trade correct (FIX 4.4 Vol 4 App D J.2): ExecRefID names the corrected fill; LastQty and LastPx are its new values.
            Message er = executionReport(venue.order(e.orderId()), 'G', e.clOrdId(), null, event);
            er.setString(19, fillExecId(e.tradeId(), e.side()));
            er.setString(31, e.price().toPlainString());
            er.setString(32, Long.toString(e.quantity()));
            er.setString(151, Long.toString(e.leavesQty()));
            er.setString(14, Long.toString(e.cumQty()));
            er.setString(6, e.avgPrice().toPlainString());
            er.setChar(39, status(e.status()));
            er.setString(527, "T" + e.tradeId());
            er.setString(58, "TRADE CORRECTED: " + e.quantity() + " @ " + e.oldPrice().toPlainString() + " -> "
                + e.price().toPlainString() + " (trade " + e.tradeId() + ")");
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
        if (event instanceof Event.OrderTriggered e) {
            // FIX 4.4 has no ExecType for a triggered stop (5.0 SP1 added L): restated by the venue.
            Message er = executionReport(venue.order(e.orderId()), 'D', e.clOrdId(), null, event);
            er.setInt(378, 8);
            er.setString(58, "TRIGGERED at " + e.tradePrice().toPlainString());
            return er;
        }
        if (event instanceof Event.OrderRepriced e) {
            // Restated by the venue: ExecRestatementReason 3, repricing of order.
            OrderView order = venue.order(e.orderId());
            Message er = executionReport(order, 'D', e.clOrdId(), null, event);
            er.setInt(378, 3);
            er.setString(58, repricedText(e, order.orderType() == OrderType.MIDPOINT_PEG, venue.priceBand(e.symbol())));
            return er;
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

    /** ExecID of one side's fill in a trade: derived from the trade, so it is the same on every replay. */
    String fillExecId(long tradeId, Side side) {
        return afterResets("T" + tradeId + (side == Side.BUY ? "-B" : "-S"));
    }

    /** Trade ids and sequence numbers restart when the venue is reset while FIX sessions stay up; ids built from them must not repeat. */
    String afterResets(String id) {
        return resets == 0 ? id : id + "." + resets;
    }

    private static char ordType(OrderType type) {
        return switch (type) {
            case MARKET -> '1';
            case LIMIT -> '2';
            case STOP -> '3';
            case STOP_LIMIT -> '4';
            case MIDPOINT_PEG -> 'P';
        };
    }

    /** Text (58) of a restatement for a re-priced order: a short sale under the price test, or a midpoint peg. */
    static String repricedText(Event.OrderRepriced e, boolean peg, Event.PriceBand band) {
        String from = e.oldPrice() == null ? "none" : e.oldPrice().toPlainString();
        if (peg) {
            String limit = e.limit() == null ? "" : "; limit " + e.limit().toPlainString();
            return e.price() == null
                ? "REPRICED " + from + " -> none (midpoint peg" + limit + "; no midpoint: off the book until both sides are quoted)"
                : "REPRICED " + from + " -> " + e.price().toPlainString() + " (midpoint peg" + limit + ")";
        }
        // Held at a Limit Up-Limit Down band (a buy at the upper one, a sell at the lower), else above the bid by the price test.
        boolean atBand = band != null && e.price().compareTo(e.side() == Side.BUY ? band.upper() : band.lower()) == 0;
        return "REPRICED " + from + " -> " + e.price().toPlainString()
            + (e.price().compareTo(e.limit()) == 0 ? " (own limit)"
                : (atBand ? " (price band; own limit " : " (short sale price test; own limit ") + e.limit().toPlainString() + ")");
    }

    private static String unsupportedExecInst(String value) {
        return "ExecInst(18) " + value + " is not supported; only 6 (post-only), M (mid-price peg) and N (non-displayed)";
    }

    /** ExecInst echoed on reports: 6 post-only, M midpoint peg, N hidden; null for none. */
    private static String execInst(boolean postOnly, boolean peg, boolean hidden) {
        java.util.StringJoiner values = new java.util.StringJoiner(" ");
        if (postOnly) values.add("6");
        if (peg) values.add("M");
        if (hidden) values.add("N");
        return values.length() == 0 ? null : values.toString();
    }

    private Message executionReport(OrderView order, char execType, String clOrdId, String origClOrdId, Event event) {
        return executionReport(order, execType, clOrdId, origClOrdId, event.time());
    }

    private Message executionReport(OrderView order, char execType, String clOrdId, String origClOrdId,
                                    java.time.LocalTime time) {
        Message er = report(Long.toString(order.orderId()), clOrdId, origClOrdId, execType, status(order.status()),
            order.symbol(), order.side(), order.cumQty(), order.leavesQty(),
            order.avgPrice() == null ? BigDecimal.ZERO : order.avgPrice(), time);
        boolean peg = order.orderType() == OrderType.MIDPOINT_PEG;
        // A midpoint peg: Price is its limit, PeggedPrice (839) where it is pegged now (FIX 4.4 only).
        describe(er, order.quantity(), order.displayQty(), order.orderType(), peg ? order.pegLimit() : order.price(),
            order.stopPrice(), order.timeInForce(), order.expireDay(), order.expireTime());
        if (order.minQty() != null) er.setString(110, Long.toString(order.minQty()));
        String execInst = execInst(order.postOnly(), peg, order.hidden());
        if (execInst != null) er.setString(18, execInst);
        if (peg && order.price() != null) er.setString(839, order.price().toPlainString());
        if (order.shortSale() != null) er.setChar(54, sideCode(order.shortSale()));
        if (order.extendedHours()) er.setString(336, EXTENDED_SESSIONS);
        return er;
    }

    private static char sideCode(ShortSale mark) {
        return mark == ShortSale.SHORT ? '5' : '6';
    }

    /** The order's own fields: quantity, peak, type, prices, time in force and expiry. */
    private void describe(Message er, long quantity, Long displayQty, OrderType orderType, BigDecimal price, BigDecimal stopPrice,
                          TimeInForce timeInForce, Integer expireDay, java.time.LocalTime expireTime) {
        er.setString(38, Long.toString(quantity));
        if (displayQty != null) er.setString(111, Long.toString(displayQty));
        er.setChar(40, ordType(orderType));
        if (price != null) er.setString(44, price.toPlainString());
        if (stopPrice != null) er.setString(99, stopPrice.toPlainString());
        er.setChar(59, switch (timeInForce) {
            case DAY -> '0';
            case GTC -> '1';
            case AT_THE_OPEN -> '2';
            case IOC -> '3';
            case FOK -> '4';
            case AT_THE_CLOSE -> '7';
            case GTD -> '6';
        });
        if (expireTime != null) {
            er.setUtcTimeStamp(126, LocalDateTime.of(dateOf(expireDay == null ? day : expireDay), expireTime), true);
        } else if (expireDay != null) {
            er.setString(432, dateOf(expireDay).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        }
    }

    private Message report(String orderId, String clOrdId, String origClOrdId, char execType, char ordStatus,
                           String symbol, Side side, long cumQty, long leavesQty, BigDecimal avgPx, Event event) {
        return report(orderId, clOrdId, origClOrdId, execType, ordStatus, symbol, side, cumQty, leavesQty, avgPx, event.time());
    }

    private Message report(String orderId, String clOrdId, String origClOrdId, char execType, char ordStatus,
                           String symbol, Side side, long cumQty, long leavesQty, BigDecimal avgPx,
                           java.time.LocalTime time) {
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
        er.setUtcTimeStamp(60, LocalDateTime.of(tradeDate(), time), true);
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
            case EXCEEDS_MAX_QUANTITY, EXCEEDS_MAX_NOTIONAL, CREDIT_LIMIT -> 3; // order exceeds limit
            case TOO_LATE -> 4; // too late to enter: past an auction-only order cutoff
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
        if (!options.dropCopies.isEmpty()) dropCopies(participant, er);
        deliver(participant, sessionId, er);
    }
}
