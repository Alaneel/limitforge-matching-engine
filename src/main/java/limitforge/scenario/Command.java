package limitforge.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import limitforge.core.CancelReason;
import limitforge.core.NewOrder;

/** One action in a scenario. Times are carried by {@link Step}. */
public sealed interface Command {
    record Submit(NewOrder order) implements Command {
    }

    /** @param as the cancel request's own client order id, or null */
    record Cancel(String participant, String clOrdId, String as) implements Command {
    }

    record Amend(String participant, String clOrdId, String as, Long quantity, BigDecimal price) implements Command {
    }

    record Halt(String symbol) implements Command {
    }

    record Resume(String symbol) implements Command {
    }

    record FailNext(String participant, int count, String text) implements Command {
    }

    /** @param reason ADMIN unless replaying a session disconnect */
    record CancelAll(String participant, CancelReason reason) implements Command {
        public CancelAll {
            reason = reason == null ? CancelReason.ADMIN : reason;
        }
    }

    /** Assertions about the venue at this point; see {@link Expectations}. */
    record Expect(JsonNode spec) implements Command {
    }
}
