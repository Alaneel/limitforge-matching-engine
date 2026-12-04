package limitforge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import limitforge.core.Event;
import limitforge.core.Venue;
import limitforge.gateway.LiveVenue;
import limitforge.gateway.ServerOptions;
import limitforge.scenario.Json;
import limitforge.scenario.ScenarioException;
import limitforge.scenario.ScenarioParser;
import limitforge.scenario.ScenarioRunner;

/**
 * A venue for a Java test: FIX and HTTP on free local ports, a manual clock, and the scenario step
 * syntax for everything else.
 *
 * <pre>{@code
 * try (TestVenue venue = TestVenue.start(Path.of("src/test/resources/venue.yaml"))) {
 *     myOms.connect("localhost", venue.fixPort());          // SenderCompID = participant id
 *     venue.step("at: '09:31:00'");
 *     venue.step("sell: {id: S1, by: MM, symbol: XYZ, qty: 100, price: '50.10'}");
 *     myOms.buy("XYZ", 100, "50.10");
 *     venue.expect("orders: {MY-OMS/ORD-1: FILLED}");          // AssertionError with the order's story if not
 * }
 * }</pre>
 */
public final class TestVenue implements AutoCloseable {
    private final LiveVenue live;

    private TestVenue(LiveVenue live) {
        this.live = live;
    }

    /** One instrument, DEMO (tick 0.01, reference 100.00, ±10% collar), clock at 08:00. */
    public static TestVenue start() {
        return start(ServerOptions.demoVenue());
    }

    /** The venue, instruments and participants of a scenario or venue file; its steps are not run. */
    public static TestVenue start(Path venueOrScenarioFile) {
        return start(ScenarioParser.parseVenue(venueOrScenarioFile));
    }

    public static TestVenue start(limitforge.core.VenueConfig config) {
        ServerOptions options = new ServerOptions();
        options.venue = config;
        options.fixPort = 0;
        options.httpPort = 0;
        return new TestVenue(LiveVenue.start(options));
    }

    public int fixPort() {
        return live.fixPort();
    }

    public int httpPort() {
        return live.httpPort();
    }

    /** The FIX TargetCompID clients must use. */
    public String compId() {
        return new ServerOptions().senderCompId;
    }

    /**
     * Runs steps written in scenario syntax: one step ("buy: {...}"), or a YAML list of steps.
     * Returns the events they produced. Failed expectations throw {@link AssertionError}.
     */
    public List<Event> step(String yaml) {
        JsonNode node = parse(yaml);
        LiveVenue.StepsResult result = live.applySteps(node.isArray() ? node : Json.array().add(node));
        if (result.error() != null) throw new IllegalStateException(result.error());
        if (!result.failures().isEmpty()) {
            StringBuilder message = new StringBuilder();
            for (ScenarioRunner.Failure failure : result.failures()) {
                message.append(failure.path()).append(" — ").append(failure.message()).append('\n');
                for (String line : failure.explanation()) message.append("    ").append(line).append('\n');
            }
            throw new AssertionError(message.toString().strip());
        }
        return result.events();
    }

    /** Checks an expectation, e.g. {@code "orders: {B1: FILLED}"}; throws AssertionError if it fails. */
    public void expect(String yaml) {
        ObjectNode step = Json.object();
        step.set("expect", parse(yaml));
        step(Json.write(step));
    }

    /** Moves the virtual clock, running any phase changes and auctions on the way. */
    public void advanceTo(String time) {
        step("at: '" + time + "'");
    }

    /** Reads venue state on the venue's own thread. */
    public <T> T query(Function<Venue, T> reader) {
        return live.query(reader);
    }

    /** Everything this venue received so far, as a scenario file. */
    public String journal() {
        return live.journal();
    }

    @Override
    public void close() {
        live.close();
    }

    private static JsonNode parse(String yaml) {
        try {
            JsonNode node = Json.YAML.readTree(yaml);
            if (node == null) throw new ScenarioException("empty step");
            return node;
        } catch (IOException e) {
            throw new ScenarioException("cannot parse: " + e.getMessage(), e);
        }
    }
}
