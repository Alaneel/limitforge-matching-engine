package limitforge.gateway;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.Map;
import limitforge.core.Event;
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
 * (continuous trading), 5 pre-close (closing call), 3 closed; TradingSessionSubID (625) as in market
 * data. Each message carries today's times (start, open, closing call, close), so an early close
 * shows. Only touched on the venue's event-loop thread.
 */
final class TradingSessionFeed {
    static final String SESSION_ID = "1";
    private final FixGateway gateway;
    /** key participant + '\0' + TradSesReqID */
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
    private Phase lastPhase;
    private int lastDay;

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

    /** After each venue event: the session moved on if the venue's session phase or day changed. */
    void onEvent(Event event, Venue venue) {
        Phase phase = venue.sessionPhase();
        if (phase == lastPhase && venue.day() == lastDay) return;
        lastPhase = phase;
        lastDay = venue.day();
        for (Subscription sub : subscriptions.values()) {
            gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), venue));
        }
    }

    void disconnected(String participant) {
        subscriptions.values().removeIf(sub -> sub.participant().equals(participant));
    }

    /** The venue was reset: subscribers get the current status again. */
    void reset(Venue venue) {
        lastPhase = venue.sessionPhase();
        lastDay = venue.day();
        for (Subscription sub : subscriptions.values()) {
            gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), venue));
        }
    }

    private Message status(String reqId, Venue venue) {
        Phase phase = venue.sessionPhase();
        Message status = new quickfix.fix44.TradingSessionStatus();
        status.setString(335, reqId);
        status.setString(336, SESSION_ID);
        status.setString(625, MarketDataFeed.sessionSubId(phase));
        status.setInt(340, switch (phase) {
            case OPENING_CALL -> 4;
            case CONTINUOUS -> 2;
            case CLOSING_CALL -> 5;
            default -> 3;
        });
        status.setBoolean(325, false); // UnsolicitedIndicator N: sent because of the request
        status.setUtcTimeStamp(341, at(venue.config().startTime()), true);
        status.setUtcTimeStamp(342, at(venue.schedule().open()), true);
        status.setUtcTimeStamp(343, at(venue.schedule().closingCall()), true);
        status.setUtcTimeStamp(344, at(venue.schedule().close()), true);
        status.setString(58, switch (phase) {
            case OPENING_CALL -> "Pre-open: opening call, day " + venue.day();
            case CONTINUOUS -> "Open: continuous trading, day " + venue.day();
            case CLOSING_CALL -> "Pre-close: closing call, day " + venue.day();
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
