package limitforge.gateway;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.Map;
import limitforge.core.Phase;
import limitforge.core.Venue;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.SessionID;

/**
 * TradingSessionStatusRequest (g) → TradingSessionStatus (h): the venue-wide trading session, as
 * opposed to one instrument's phase (SecurityStatus). The venue has one session a day,
 * TradingSessionID (336) {@value #SESSION_ID}. A subscription gets the current status and then one
 * message each time the session moves on: TradSesStatus (340) 4 pre-open (opening call), 2 open
 * (continuous trading, or a pre-market or post-market session for extended-hours orders), 5
 * pre-close (closing call), 3 closed, 1 halted (a market-wide circuit breaker halt);
 * TradingSessionSubID (625) as in market data. Each message carries today's times (start, open,
 * closing call, close, and the post-market end if there is one), so an early close shows. Only touched on the venue's event-loop thread.
 */
final class TradingSessionFeed {
    static final String SESSION_ID = "1";
    private final FixGateway gateway;
    /** key participant + '\0' + TradSesReqID */
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
    /** TradSesStatus and Text of the last update sent to subscribers: the same one is not sent twice. */
    private String lastSent;

    private record Subscription(String participant, SessionID sessionId, String reqId) {
    }

    TradingSessionFeed(FixGateway gateway) {
        this.gateway = gateway;
    }

    void request(Message request, String participant, SessionID sessionId, Venue venue) throws FieldNotFound {
        String reqId = request.getString(335);
        char subscription = request.getChar(263);
        String key = participant + '\0' + reqId;
        if (subscription == '2') {
            subscriptions.remove(key);
            return;
        }
        String session = request.isSetField(336) ? request.getString(336) : null;
        if (session != null && !session.equals(SESSION_ID)) {
            gateway.deliver(participant, sessionId, rejected(request, reqId, session, sessionId, venue));
            return;
        }
        if (subscription == '1') subscriptions.put(key, new Subscription(participant, sessionId, reqId));
        gateway.deliver(participant, sessionId, status(reqId, venue));
    }

    /**
     * The venue's session or trading day changed ({@link Venue#addSessionListener}): after the
     * change's own events, so the closing auction's fills come before "closed".
     */
    void sessionChanged(Venue venue) {
        // A market-wide halt at the opening auction changes the session twice at one instant (halted,
        // then the schedule's open, still halted): subscribers hear it once.
        String key = key(venue);
        if (key.equals(lastSent)) return;
        lastSent = key;
        for (Subscription sub : subscriptions.values()) {
            gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), venue));
        }
    }

    void disconnected(String participant) {
        subscriptions.values().removeIf(sub -> sub.participant().equals(participant));
    }

    /** The venue was reset: subscribers get the current status again. */
    void reset(Venue venue) {
        lastSent = key(venue);
        for (Subscription sub : subscriptions.values()) {
            gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), venue));
        }
    }

    private String key(Venue venue) {
        Message status = status("", venue);
        try {
            return status.getInt(340) + "|" + status.getString(58);
        } catch (FieldNotFound e) {
            throw new IllegalStateException(e);
        }
    }

    private Message status(String reqId, Venue venue) {
        Phase phase = venue.sessionPhase();
        // A market-wide circuit breaker halts the whole session until it ends (Level 3: until the close).
        boolean halted = venue.marketWideHalt() != 0 && phase != Phase.CLOSED;
        Message status = new quickfix.fix44.TradingSessionStatus();
        status.setString(335, reqId);
        status.setString(336, SESSION_ID);
        status.setString(625, MarketDataFeed.sessionSubId(halted ? Phase.HALTED : phase));
        status.setInt(340, halted ? 1 : switch (phase) {
            case OPENING_CALL -> 4;
            case CONTINUOUS, PRE_MARKET, POST_MARKET -> 2; // extended hours: open, for orders eligible for them
            case CLOSING_CALL -> 5;
            default -> 3;
        });
        status.setBoolean(325, false); // UnsolicitedIndicator N: sent because of the request
        // A venue started after the open (or reset in realtime) still had its session start by the open.
        LocalTime start = venue.config().startTime();
        if (start.isAfter(venue.schedule().open())) start = venue.schedule().open();
        // With extended hours the session starts with the pre-market session, whenever the venue started.
        if (venue.schedule().preMarket() != null) start = venue.schedule().preMarket();
        status.setUtcTimeStamp(341, at(start), true);
        status.setUtcTimeStamp(342, at(venue.schedule().open()), true);
        status.setUtcTimeStamp(343, at(venue.schedule().closingCall()), true);
        status.setUtcTimeStamp(344, at(venue.schedule().close()), true);
        if (venue.schedule().postMarket() != null) status.setUtcTimeStamp(345, at(venue.schedule().postMarket()), true);
        status.setString(58, halted ? "Halted: market-wide circuit breaker Level " + venue.marketWideHalt()
            + (venue.marketWideHaltEnds() == null ? " for the rest of the day" : " until " + limitforge.scenario.Json.time(venue.marketWideHaltEnds()))
            + ", day " + venue.day() : switch (phase) {
            case OPENING_CALL -> "Pre-open: opening call, day " + venue.day();
            case CONTINUOUS -> "Open: continuous trading, day " + venue.day();
            case CLOSING_CALL -> "Pre-close: closing call, day " + venue.day();
            case PRE_MARKET -> "Open: pre-market session, extended-hours orders only, day " + venue.day();
            case POST_MARKET -> "Open: post-market session, extended-hours orders only, day " + venue.day();
            default -> "Closed, day " + venue.day();
        });
        return status;
    }

    private LocalDateTime at(LocalTime time) {
        return LocalDateTime.of(gateway.tradeDate(), time);
    }

    /**
     * An unknown TradingSessionID: FIX 4.4 answers TradSesStatus 6 (request rejected) with
     * TradSesStatusRejReason 1 (unknown or invalid TradingSessionID). FIX 4.2 has neither, so a
     * FIX 4.2 session gets a BusinessMessageReject instead.
     */
    private Message rejected(Message request, String reqId, String session, SessionID sessionId, Venue venue)
        throws FieldNotFound {
        String text = "Unknown TradingSessionID " + session + "; the venue's session is " + SESSION_ID;
        if (Fix42.BEGIN_STRING.equals(sessionId.getBeginString())) {
            Message reject = new quickfix.fix44.BusinessMessageReject();
            reject.setInt(45, request.getHeader().getInt(34));
            reject.setString(372, "g");
            reject.setString(379, reqId);
            reject.setInt(380, 0); // other
            reject.setString(58, text);
            return reject;
        }
        Message status = new quickfix.fix44.TradingSessionStatus();
        status.setString(335, reqId);
        status.setString(336, session);
        status.setInt(340, 6);
        status.setInt(567, 1);
        status.setString(58, text);
        return status;
    }
}
