package limitforge.scenario;

import java.util.ArrayList;
import java.util.List;
import limitforge.core.Venue;

/** Runs a scenario on a fresh venue and checks its expectations. */
public final class ScenarioRunner {
    private ScenarioRunner() {
    }

    public record Failure(int step, String path, String message, List<String> explanation) {
        public String headline() {
            return "step " + step + ": " + path + " — " + message;
        }
    }

    public record Result(Scenario scenario, Venue venue, List<Failure> failures, String error, long nanos) {
        public boolean passed() {
            return failures.isEmpty() && error == null;
        }

        public int expectations() {
            int count = 0;
            for (Step step : scenario.steps()) if (step.command() instanceof Command.Expect) count++;
            return count;
        }
    }

    public static Result run(Scenario scenario) {
        long started = System.nanoTime();
        ScenarioSession session = new ScenarioSession(scenario.config());
        List<Failure> failures = new ArrayList<>();
        for (Step step : scenario.steps()) {
            try {
                failures.addAll(session.execute(step));
            } catch (RuntimeException e) {
                return new Result(scenario, session.venue(), failures, "step " + step.number() + ": " + e.getMessage(),
                    System.nanoTime() - started);
            }
        }
        return new Result(scenario, session.venue(), failures, null, System.nanoTime() - started);
    }

    /** Applies one non-expect command to a venue. Shared with the live server's replay. */
    public static void apply(Venue venue, Command command) {
        if (command instanceof Command.Submit submit) {
            venue.submit(submit.order());
        } else if (command instanceof Command.Cancel cancel) {
            venue.cancel(cancel.participant(), cancel.clOrdId(), cancel.as());
        } else if (command instanceof Command.Amend amend) {
            venue.replace(amend.participant(), amend.clOrdId(), amend.as(), amend.quantity(), amend.price(), amend.stopPrice());
        } else if (command instanceof Command.Halt halt) {
            venue.halt(halt.symbol());
        } else if (command instanceof Command.Resume resume) {
            venue.resume(resume.symbol());
        } else if (command instanceof Command.RestrictShortSales restrict) {
            venue.restrictShortSales(restrict.symbol());
        } else if (command instanceof Command.MarketWideHalt halt) {
            venue.marketWideHalt(halt.level());
        } else if (command instanceof Command.NextDay) {
            venue.nextDay();
        } else if (command instanceof Command.Bust bust) {
            venue.bust(bust.tradeId());
        } else if (command instanceof Command.Correct correct) {
            venue.correct(correct.tradeId(), correct.price());
        } else if (command instanceof Command.FailNext fail) {
            venue.injectRejects(fail.participant(), fail.count(), fail.text());
        } else if (command instanceof Command.CancelAll all) {
            venue.cancelAll(all.participant(), all.reason(), all.symbol(), all.side());
        } else if (command instanceof Command.Quote quote) {
            venue.quote(quote.participant(), quote.quoteId(), quote.entries(), quote.reset());
        } else if (command instanceof Command.CancelQuotes cancel) {
            venue.cancelQuotes(cancel.participant(), cancel.symbols(), cancel.reason());
        } else if (command instanceof Command.Block block) {
            venue.block(block.participant(), block.cancel());
        } else if (command instanceof Command.Unblock unblock) {
            venue.unblock(unblock.participant());
        } else {
            throw new IllegalArgumentException("not an action: " + command);
        }
    }
}
