package limitforge.gateway;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import limitforge.core.Event;
import limitforge.core.Side;
import limitforge.core.Venue;
import quickfix.Field;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.Message;
import quickfix.SessionID;

/**
 * Trade reconciliation, FIX 4.4: a TradeCaptureReportRequest (AD) is answered from the venue's
 * history with one TradeCaptureReportRequestAck (AQ) and a TradeCaptureReport (AE) per fill, bust
 * and correction the requester may see, in the order they happened (LSEG's own trade book
 * download; CME's STP snapshot). A session sees its own fills, and a drop copy session also those of
 * the participants it covers. Snapshots only, from the venue as it is now (every trading day since
 * it started or was reset).
 */
final class TradeCaptureReports {

    /** Filters a request may use; anything else is refused rather than ignored, so no client gets more than it asked for. */
    private static final Set<Integer> SUPPORTED = Set.of(568, 569, 263, 571, 17, 150, 37, 11, 880, 55, 580, 54, 725, 58, 354, 355);

    private final FixGateway gateway;
    private final ServerOptions options;

    TradeCaptureReports(FixGateway gateway, ServerOptions options) {
        this.gateway = gateway;
        this.options = options;
    }

    /** One report: a fill, or a bust or correction of one, for one side of a trade. */
    private record Report(String reportId, String refId, char transType, char reportType, char execType, String execId,
                          String fillExecId, long tradeId, String participant, long orderId, String clOrdId, String symbol,
                          Side side, long quantity, BigDecimal price, LocalDate date, LocalTime time) {
    }

    /** The request's filters, once checked. */
    private record Filter(String reportId, String execId, Character execType, String orderId, String clOrdId,
                          String matchId, String symbol, Side side, LocalDateTime from, LocalDateTime to) {
    }

    /** A refusal: TradeRequestResult (749) and why. */
    private record Refusal(int result, String text) {
    }

    /** Event-loop thread. */
    void request(Message message, String participant, SessionID sessionId, Venue venue) throws FieldNotFound {
        String reqId = message.getString(568);
        String type = message.getString(569);
        String subscription = message.isSetField(263) ? message.getString(263) : null;
        Filter filter = null;
        Refusal refusal;
        try {
            refusal = check(message, type, subscription, venue);
            if (refusal == null) filter = filter(message);
        } catch (IllegalArgumentException e) {
            refusal = new Refusal(99, e.getMessage());
        }
        if (refusal != null) {
            Message ack = ack(reqId, type, subscription, refusal.result(), '2');
            ack.setString(58, refusal.text());
            gateway.deliver(participant, sessionId, ack);
            return;
        }
        List<Report> matching = new ArrayList<>();
        for (Report report : reports(venue, participant)) if (matches(report, filter)) matching.add(report);
        Message ack = ack(reqId, type, subscription, 0, matching.isEmpty() ? '1' : '0');
        ack.setInt(748, matching.size());
        if (matching.isEmpty()) ack.setString(58, "No trades match");
        gateway.deliver(participant, sessionId, ack);
        for (int i = 0; i < matching.size(); i++) {
            gateway.deliver(participant, sessionId, report(matching.get(i), reqId, subscription, matching.size(),
                i == matching.size() - 1));
        }
    }

    private Refusal check(Message message, String type, String subscription, Venue venue) throws FieldNotFound {
        // TradeRequestType 0 (all trades) and 1 (matched trades matching the criteria): every trade
        // here is matched, so both mean the requester's trades that match the filters.
        if (!type.equals("0") && !type.equals("1")) {
            return new Refusal(8, "TradeRequestType(569) " + type + " is not supported: use 0 or 1");
        }
        if (subscription != null && !subscription.equals("0")) {
            return new Refusal(99, "Only snapshots are supported: SubscriptionRequestType(263) must be 0");
        }
        if (message.isSetField(725) && !message.getString(725).equals("0")) {
            return new Refusal(4, "Reports are only sent in band: ResponseTransportType(725) must be 0");
        }
        for (Iterator<Field<?>> fields = message.iterator(); fields.hasNext(); ) {
            int tag = fields.next().getTag();
            if (!SUPPORTED.contains(tag)) return new Refusal(99, "Filtering by tag " + tag + " is not supported");
        }
        if (message.isSetField(55) && !venue.symbols().contains(message.getString(55))) {
            return new Refusal(1, "Unknown symbol " + message.getString(55));
        }
        return null;
    }

    private static Filter filter(Message message) throws FieldNotFound {
        Character execType = null;
        if (message.isSetField(150)) {
            execType = message.getChar(150);
            if (execType != 'F' && execType != 'G' && execType != 'H') {
                throw new IllegalArgumentException("ExecType(150) must be F (trades), G (corrections) or H (busts)");
            }
        }
        Side side = null;
        if (message.isSetField(54)) {
            String value = message.getString(54);
            side = value.equals("1") ? Side.BUY : value.equals("2") ? Side.SELL : null;
            if (side == null) throw new IllegalArgumentException("Side(54) must be 1 or 2");
        }
        LocalDateTime from = null;
        LocalDateTime to = null;
        if (message.isSetField(580)) {
            List<Group> dates = message.getGroups(580);
            if (dates.isEmpty() || dates.size() > 2) {
                throw new IllegalArgumentException("NoDates(580) must be 1 (since) or 2 (from and to)");
            }
            from = bound(dates.get(0), false);
            if (dates.size() == 2) to = bound(dates.get(1), true);
        }
        return new Filter(string(message, 571), string(message, 17), execType, string(message, 37), string(message, 11),
            string(message, 880), string(message, 55), side, from, to);
    }

    /** A NoDates entry: TradeDate (75), and TransactTime (60) if given; without it, the start or end of that day. */
    private static LocalDateTime bound(Group entry, boolean end) throws FieldNotFound {
        if (!entry.isSetField(75)) throw new IllegalArgumentException("Each NoDates(580) entry needs TradeDate(75)");
        LocalDate date;
        try {
            date = LocalDate.parse(entry.getString(75), DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("TradeDate(75) must be YYYYMMDD, got " + entry.getString(75));
        }
        if (entry.isSetField(60)) {
            LocalDateTime time = entry.getUtcTimeStamp(60);
            if (!time.toLocalDate().equals(date)) {
                throw new IllegalArgumentException("TransactTime(60) must be on its entry's TradeDate(75)");
            }
            return time;
        }
        return end ? date.atTime(LocalTime.MAX) : date.atStartOfDay();
    }

    private static String string(Message message, int tag) throws FieldNotFound {
        return message.isSetField(tag) ? message.getString(tag) : null;
    }

    /** Every report the participant may see, oldest first; busts and corrections refer to the version before. */
    private List<Report> reports(Venue venue, String participant) {
        Set<String> covered = options.dropCopies.get(participant);
        List<Report> out = new ArrayList<>();
        Map<String, String> latest = new HashMap<>();
        int day = 1;
        for (Event event : venue.events()) {
            if (event instanceof Event.DayStarted started) {
                day = started.day();
                continue;
            }
            Report report = null;
            String key;
            if (event instanceof Event.Fill e) {
                key = e.tradeId() + ":" + e.side();
                report = new Report(id(e.seq()), null, '0', '0', 'F', gateway.fillExecId(e.tradeId(), e.side()),
                    gateway.fillExecId(e.tradeId(), e.side()), e.tradeId(), e.participant(), e.orderId(), e.clOrdId(),
                    e.symbol(), e.side(), e.quantity(), e.price(), gateway.dateOf(day), e.time());
            } else if (event instanceof Event.FillBusted e) {
                key = e.tradeId() + ":" + e.side();
                report = new Report(id(e.seq()), latest.get(key), '1', '7', 'H', null,
                    gateway.fillExecId(e.tradeId(), e.side()), e.tradeId(), e.participant(), e.orderId(), e.clOrdId(),
                    e.symbol(), e.side(), e.quantity(), e.price(), gateway.dateOf(day), e.time());
            } else if (event instanceof Event.FillCorrected e) {
                key = e.tradeId() + ":" + e.side();
                report = new Report(id(e.seq()), latest.get(key), '2', '5', 'G', null,
                    gateway.fillExecId(e.tradeId(), e.side()), e.tradeId(), e.participant(), e.orderId(), e.clOrdId(),
                    e.symbol(), e.side(), e.quantity(), e.price(), gateway.dateOf(day), e.time());
            } else {
                continue;
            }
            latest.put(key, report.reportId());
            boolean visible = report.participant().equals(participant)
                || covered != null && (covered.isEmpty() || covered.contains(report.participant()));
            if (visible) out.add(report);
        }
        return out;
    }

    /** TradeReportID: the event's sequence number, so it is the same on every replay (and new after a reset). */
    private String id(long seq) {
        return gateway.afterResets("R" + seq);
    }

    private static boolean matches(Report report, Filter filter) {
        LocalDateTime when = LocalDateTime.of(report.date(), report.time());
        return (filter.reportId() == null || filter.reportId().equals(report.reportId()))
            // ExecID names a fill: its bust or correction is part of its history.
            && (filter.execId() == null || filter.execId().equals(report.fillExecId()))
            && (filter.execType() == null || filter.execType() == report.execType())
            && (filter.orderId() == null || filter.orderId().equals(Long.toString(report.orderId())))
            && (filter.clOrdId() == null || filter.clOrdId().equals(report.clOrdId()))
            && (filter.matchId() == null || filter.matchId().equals("T" + report.tradeId()))
            && (filter.symbol() == null || filter.symbol().equals(report.symbol()))
            && (filter.side() == null || filter.side() == report.side())
            && (filter.from() == null || !when.isBefore(filter.from()))
            && (filter.to() == null || !when.isAfter(filter.to()));
    }

    private static Message ack(String reqId, String type, String subscription, int result, char status) {
        Message ack = new quickfix.fix44.TradeCaptureReportRequestAck();
        ack.setString(568, reqId);
        ack.setString(569, type);
        if (subscription != null) ack.setString(263, subscription);
        ack.setInt(749, result);
        ack.setChar(750, status);
        return ack;
    }

    private Message report(Report report, String reqId, String subscription, int total, boolean last) {
        Message ae = new quickfix.fix44.TradeCaptureReport();
        ae.setString(571, report.reportId());
        ae.setChar(487, report.transType());
        ae.setChar(856, report.reportType());
        ae.setString(568, reqId);
        ae.setChar(828, '0'); // TrdType: regular trade
        ae.setChar(150, report.execType());
        ae.setInt(748, total);
        ae.setBoolean(912, last);
        ae.setBoolean(325, false); // UnsolicitedIndicator: answers a request
        if (subscription != null) ae.setString(263, subscription);
        if (report.refId() != null) ae.setString(572, report.refId());
        ae.setString(880, "T" + report.tradeId()); // as SecondaryExecID (527) on the fill's ExecutionReport
        if (report.execId() != null) ae.setString(17, report.execId()); // the fill's ExecID
        ae.setBoolean(570, false);
        ae.setString(55, report.symbol());
        ae.setString(32, Long.toString(report.quantity()));
        ae.setString(31, report.price().toPlainString());
        ae.setString(75, report.date().format(DateTimeFormatter.BASIC_ISO_DATE));
        ae.setUtcTimeStamp(60, LocalDateTime.of(report.date(), report.time()), true);
        quickfix.fix44.TradeCaptureReport.NoSides side = new quickfix.fix44.TradeCaptureReport.NoSides();
        side.setChar(54, report.side() == Side.BUY ? '1' : '2');
        side.setString(37, Long.toString(report.orderId()));
        if (report.clOrdId() != null) side.setString(11, report.clOrdId());
        quickfix.fix44.TradeCaptureReport.NoSides.NoPartyIDs party = new quickfix.fix44.TradeCaptureReport.NoSides.NoPartyIDs();
        party.setString(448, report.participant());
        party.setChar(447, 'D'); // proprietary
        party.setInt(452, 1); // executing firm
        side.addGroup(party);
        ae.addGroup(side);
        return ae;
    }
}
