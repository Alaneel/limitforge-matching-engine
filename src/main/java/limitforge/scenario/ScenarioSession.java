package limitforge.scenario;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import limitforge.core.Event;
import limitforge.core.OrderView;
import limitforge.core.Venue;
import limitforge.core.VenueConfig;

/**
 * A venue plus the bookkeeping needed to execute scenario steps against it. Used both for scenario
 * files and for steps posted to a live server, so the two always behave the same way.
 */
public final class ScenarioSession {
    private final Venue venue;
    private long windowStart;

    public ScenarioSession(VenueConfig config) {
        this.venue = new Venue(config);
    }

    public Venue venue() {
        return venue;
    }

    /**
     * Executes one step. Returns expectation failures (empty for actions).
     *
     * @throws RuntimeException if the step cannot be executed (for example time going backwards)
     */
    public List<ScenarioRunner.Failure> execute(Step step) {
        if (step.at() != null) venue.advanceTo(step.at());
        Command command = step.command();
        if (command == null) return List.of();
        if (command instanceof Command.Expect expect) {
            List<Event> window = venue.eventsAfter(windowStart);
            List<ScenarioRunner.Failure> failures = new ArrayList<>();
            for (Expectations.Failure failure : Expectations.check(expect.spec(), venue, window)) {
                failures.add(new ScenarioRunner.Failure(step.number(), failure.path(), failure.message(),
                    explain(failure.orders())));
            }
            windowStart = venue.lastSeq();
            return failures;
        }
        ScenarioRunner.apply(venue, command);
        return List.of();
    }

    private List<String> explain(Set<OrderView> orders) {
        List<String> lines = new ArrayList<>();
        for (OrderView order : new LinkedHashSet<>(orders)) {
            OrderView current = venue.order(order.orderId());
            lines.addAll(Explainer.explain(venue, current == null ? order : current));
        }
        return lines;
    }
}
