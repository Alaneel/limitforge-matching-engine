package limitforge.gateway;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import limitforge.core.Event;
import limitforge.core.LimitState;
import limitforge.core.Phase;
import limitforge.core.Venue;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.SessionID;

/**
 * SecurityStatusRequest (e) → SecurityStatus (f): tells a trading system, on its order-entry
 * session, whether an instrument can trade now. A subscription gets the current status and then
 * one message per phase change, in the same per-participant stream as its execution reports.
 *
 * <p>SecurityTradingStatus (326) says what the client may expect: 21 pre-open (orders collect for an
 * auction), 17 ready to trade, 3 resume (continuous trading again after a halt or interruption of it),
 * 2 trading halt (halt or volatility interruption), 18 end of session, 20 unknown symbol.
 * TradingSessionSubID (625) gives the exact phase, as in market data. Only touched on the venue's
 * event-loop thread.
 */
final class SecurityStatusFeed {
    private final FixGateway gateway;
    /** key participant + '\0' + SecurityStatusReqID */
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
    private final Map<String, Phase> lastPhase = new HashMap<>();
    /** The bands and limit state in the last status sent to a symbol's subscribers. */
    private final Map<String, String> sentBands = new HashMap<>();
    /** Instruments that have been in continuous trading today: only those can "resume". */
    private final java.util.Set<String> continuousToday = new java.util.HashSet<>();

    private record Subscription(String participant, SessionID sessionId, String reqId, String symbol) {
    }

    SecurityStatusFeed(FixGateway gateway) {
        this.gateway = gateway;
    }

    void request(Message request, String participant, SessionID sessionId, Venue venue) throws FieldNotFound {
        String reqId = request.getString(324);
        String symbol = request.getString(55);
        char subscription = request.getChar(263);
        String key = participant + '\0' + reqId;
        if (subscription == '2') {
            subscriptions.remove(key);
            return;
        }
        if (!venue.symbols().contains(symbol)) {
            Message status = message(reqId, symbol, venue.now());
            status.setInt(326, 20);
            status.setString(58, "Unknown symbol " + symbol);
            gateway.deliver(participant, sessionId, status);
            return;
        }
        if (subscription == '1') subscriptions.put(key, new Subscription(participant, sessionId, reqId, symbol));
        gateway.deliver(participant, sessionId, status(reqId, symbol, venue, false));
    }

    void onEvent(Event event, Venue venue) {
        if (event instanceof Event.DayStarted) continuousToday.clear();
        // The venue's first phases came before this feed saw any event (a venue started in continuous
        // trading): learn the phase the first time the symbol shows up, so a resume is still a resume.
        String symbol = event.symbol();
        if (symbol != null && !lastPhase.containsKey(symbol) && !(event instanceof Event.PhaseChanged)) {
            lastPhase.put(symbol, venue.phase(symbol));
            if (venue.phase(symbol) == Phase.CONTINUOUS) continuousToday.add(symbol);
        }
        // A market-wide halt that escalates (Level 2 during Level 1, Level 3), or Level 3 over an operator
        // halt, changes no phase of the instruments already halted, but their status text.
        if (event instanceof Event.MarketWideHalt halt) {
            for (String halted : venue.symbols()) {
                if (venue.phase(halted) == Phase.HALTED && (venue.marketHalted(halted) || halt.level() == 3)) {
                    publish(halted, venue, false);
                }
            }
            return;
        }
        // An interruption extended until resumed, or a Limit Up-Limit Down pause extended by five
        // minutes, changes no phase, but its end time does.
        if (event instanceof Event.VolatilityInterruption vi && (vi.endsAt() == null || "LULD".equals(vi.range()))
            && venue.phase(vi.symbol()) == Phase.VOLATILITY_INTERRUPTION) {
            publish(vi.symbol(), venue, false);
            return;
        }
        // New Limit Up-Limit Down bands or a limit state: the same status with the new band prices.
        // Not again when the status just sent already had them (the phase change that started continuous trading).
        if (event instanceof Event.PriceBand || event instanceof Event.LimitStateChanged) {
            if (venue.phase(event.symbol()) == Phase.CONTINUOUS && !bandKey(event.symbol(), venue).equals(sentBands.get(event.symbol()))) {
                publish(event.symbol(), venue, false);
            }
            return;
        }
        if (!(event instanceof Event.PhaseChanged change)) return;
        Phase previous = lastPhase.put(change.symbol(), change.phase());
        boolean resumed = change.phase() == Phase.CONTINUOUS && continuousToday.contains(change.symbol())
            && (previous == Phase.HALTED || previous == Phase.VOLATILITY_INTERRUPTION);
        if (change.phase() == Phase.CONTINUOUS) continuousToday.add(change.symbol());
        publish(change.symbol(), venue, resumed);
    }

    /** The bands and limit state a status for the symbol carries now ("" without bands). */
    private static String bandKey(String symbol, Venue venue) {
        Event.PriceBand band = venue.priceBand(symbol);
        return band == null ? "" : band.lower().toPlainString() + "/" + band.upper().toPlainString() + "/" + venue.limitState(symbol);
    }

    private void publish(String symbol, Venue venue, boolean resumed) {
        sentBands.put(symbol, bandKey(symbol, venue));
        for (Subscription sub : subscriptions.values()) {
            if (sub.symbol().equals(symbol)) {
                gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), sub.symbol(), venue, resumed));
            }
        }
    }

    void disconnected(String participant) {
        subscriptions.values().removeIf(sub -> sub.participant().equals(participant));
    }

    /** The venue was reset: subscribers get the current status again. */
    void reset(Venue venue) {
        lastPhase.clear();
        continuousToday.clear();
        for (String symbol : venue.symbols()) {
            lastPhase.put(symbol, venue.phase(symbol));
            if (venue.phase(symbol) == Phase.CONTINUOUS) continuousToday.add(symbol);
        }
        for (Subscription sub : subscriptions.values()) {
            gateway.deliver(sub.participant(), sub.sessionId(), status(sub.reqId(), sub.symbol(), venue, false));
        }
    }

    private Message status(String reqId, String symbol, Venue venue, boolean resumed) {
        Phase phase = venue.phase(symbol);
        Message status = message(reqId, symbol, venue.now());
        status.setInt(326, switch (phase) {
            case OPENING_CALL, CLOSING_CALL -> 21;
            case CONTINUOUS -> resumed ? 3 : 17;
            case HALTED, VOLATILITY_INTERRUPTION -> 2;
            case CLOSED -> 18;
            case PRE_MARKET, POST_MARKET -> 17; // trading, for extended-hours orders
        });
        status.setString(625, MarketDataFeed.sessionSubId(phase));
        status.setString(58, switch (phase) {
            case OPENING_CALL -> "Opening call: orders collect for the opening auction";
            case CONTINUOUS -> "Continuous trading";
            case CLOSING_CALL -> "Closing call: orders collect for the closing auction";
            case HALTED -> venue.marketWideHalt() == 3
                ? "Halted by the market-wide circuit breaker (Level 3) for the rest of the day"
                : !venue.marketHalted(symbol) ? "Halted: orders collect for a re-opening auction"
                : "Halted by the market-wide circuit breaker (Level " + venue.marketWideHalt() + "): orders collect for "
                    + (venue.opensAfterMarketHalt(symbol) ? "the opening auction" : "a re-opening auction") + " at "
                    + limitforge.scenario.Json.time(venue.marketWideHaltEnds());
            case VOLATILITY_INTERRUPTION -> {
                LocalTime ends = venue.interruptionEnds(symbol);
                yield "Volatility interruption: orders collect for an auction"
                    + (ends == null ? ", extended until resumed" : " at " + ends);
            }
            case CLOSED -> "Closed";
            case PRE_MARKET -> "Pre-market session: extended-hours orders trade; regular-hours orders wait for the opening auction";
            case POST_MARKET -> "Post-market session: extended-hours orders trade";
        });
        Event.PriceBand band = venue.priceBand(symbol);
        if (band != null) {
            // Limit Up-Limit Down: HighPx and LowPx carry the bands, as a SIP's LULD price band message does.
            status.setDecimal(332, band.upper());
            status.setDecimal(333, band.lower());
            LimitState limit = venue.limitState(symbol);
            String text;
            try {
                text = status.getString(58);
            } catch (FieldNotFound e) {
                throw new IllegalStateException(e);
            }
            status.setString(58, text + "; price band " + band.lower().toPlainString() + " - "
                + band.upper().toPlainString() + (limit == LimitState.NORMAL ? ""
                : limit == LimitState.LIMIT_DOWN ? "; limit down" : "; limit up"));
        }
        return status;
    }

    private Message message(String reqId, String symbol, LocalTime time) {
        Message status = new quickfix.fix44.SecurityStatus();
        status.setString(324, reqId);
        status.setString(55, symbol);
        status.setBoolean(325, false); // UnsolicitedIndicator N: sent because of the request
        status.setUtcTimeStamp(60, LocalDateTime.of(gateway.tradeDate(), time), true);
        return status;
    }
}
