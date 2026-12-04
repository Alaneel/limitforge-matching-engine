package limitforge.gateway;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import quickfix.ConfigError;
import quickfix.DataDictionary;
import quickfix.Field;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.Message;
import quickfix.field.MsgType;

/**
 * Turns the FIX 4.4 messages the gateway builds into FIX 4.2 for sessions that logged on with
 * BeginString FIX.4.2. Driven by QuickFIX/J's own FIX42 dictionary: fields 4.2 does not define for
 * the message (or repeating group) are dropped, and the values that changed meaning are mapped:
 *
 * <ul>
 *   <li>ExecutionReport gets ExecTransType (20): 0 new, or 3 status for an order status answer, whose
 *       ExecType is then the order's status (4.4 ExecType I does not exist).</li>
 *   <li>ExecType F (trade) becomes 1 partial fill or 2 fill.</li>
 *   <li>ExecType H (trade cancel) becomes ExecTransType 1 cancel, which 4.2 uses to cancel the
 *       execution named by ExecRefID, with the order's status as ExecType; ExecType G (trade
 *       correct) becomes ExecTransType 2 correct in the same way.</li>
 *   <li>At-the-close orders: TimeInForce 7 does not exist; OrdType becomes 5 market on close or
 *       B limit on close.</li>
 *   <li>OrdRejReason and CxlRejReason codes 4.2 lacks become 0 / 2 (broker option); an
 *       ExecRestatementReason 4.2 lacks is dropped.</li>
 * </ul>
 */
final class Fix42 {
    static final String BEGIN_STRING = "FIX.4.2";
    private static final Logger log = LoggerFactory.getLogger(Fix42.class);
    private static final DataDictionary DICTIONARY = load();

    private Fix42() {
    }

    private static DataDictionary load() {
        try {
            return new DataDictionary("FIX42.xml");
        } catch (ConfigError e) {
            throw new IllegalStateException("cannot load FIX42.xml", e);
        }
    }

    static Message adapt(Message message) {
        try {
            String type = message.getHeader().getString(MsgType.FIELD);
            message.getHeader().setString(8, BEGIN_STRING);
            if (MsgType.EXECUTION_REPORT.equals(type)) executionReport(message);
            if (message.isSetField(59) && message.getChar(59) == '7') {
                message.removeField(59);
                message.setChar(40, message.isSetField(40) && message.getChar(40) == '1' ? '5' : 'B');
            }
            if (message.isSetField(103) && !DICTIONARY.isFieldValue(103, message.getString(103))) message.setInt(103, 0);
            if (message.isSetField(102) && !DICTIONARY.isFieldValue(102, message.getString(102))) message.setInt(102, 2);
            // ExecRestatementReason: 4.2 has 0-5 only (no 8, market option, used for triggered stops); the Text says why.
            if (message.isSetField(378) && !DICTIONARY.isFieldValue(378, message.getString(378))) message.removeField(378);
            // SecurityTradingStatus: 4.2 stops at 20 (no 21 pre-open); the status is left out rather than guessed.
            if (message.isSetField(326) && !DICTIONARY.isFieldValue(326, message.getString(326))) message.removeField(326);
            prune(message, type);
            return message;
        } catch (FieldNotFound e) {
            throw new IllegalStateException("cannot convert to FIX 4.2: " + message, e);
        }
    }

    private static void executionReport(Message er) throws FieldNotFound {
        char execType = er.getChar(150);
        if (execType == 'I') {
            er.setChar(20, '3');
            er.setChar(150, er.getChar(39));
        } else if (execType == 'H') {
            er.setChar(20, '1');
            er.setChar(150, er.getChar(39));
        } else if (execType == 'G') {
            er.setChar(20, '2');
            er.setChar(150, er.getChar(39));
        } else {
            er.setChar(20, '0');
            if (execType == 'F') er.setChar(150, er.getChar(39) == '2' ? '2' : '1');
        }
    }

    /** Drops body and group fields the FIX 4.2 dictionary does not define for this message. */
    private static void prune(Message message, String msgType) {
        List<Integer> unknown = new ArrayList<>();
        for (Iterator<Field<?>> fields = message.iterator(); fields.hasNext(); ) {
            int tag = fields.next().getTag();
            if (!DICTIONARY.isMsgField(msgType, tag)) unknown.add(tag);
        }
        for (int tag : unknown) message.removeField(tag);
        for (Iterator<Integer> groupTags = message.groupKeyIterator(); groupTags.hasNext(); ) {
            int groupTag = groupTags.next();
            DataDictionary.GroupInfo info = DICTIONARY.getGroup(msgType, groupTag);
            if (info == null) {
                log.warn("FIX 4.2 {} has no group {}; dropped", msgType, groupTag);
                continue;
            }
            for (Group group : message.getGroups(groupTag)) pruneGroup(group, info.getDataDictionary());
        }
    }

    private static void pruneGroup(Group group, DataDictionary groupDictionary) {
        List<Integer> unknown = new ArrayList<>();
        for (Iterator<Field<?>> fields = group.iterator(); fields.hasNext(); ) {
            int tag = fields.next().getTag();
            if (!isGroupMember(groupDictionary, tag)) unknown.add(tag);
        }
        for (int tag : unknown) group.removeField(tag);
    }

    private static boolean isGroupMember(DataDictionary groupDictionary, int tag) {
        for (int member : groupDictionary.getOrderedFields()) {
            if (member == tag) return true;
        }
        return false;
    }
}
