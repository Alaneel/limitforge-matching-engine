package limitforge.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalTime;
import java.util.concurrent.TimeUnit;
import limitforge.core.Phase;
import limitforge.core.VenueConfig;
import limitforge.scenario.Json;
import org.junit.jupiter.api.Test;

class RealtimeClockTest {
    @Test
    void virtualTimeFollowsTheWallClockAtTheConfiguredSpeed() throws Exception {
        VenueConfig demo = ServerOptions.demoVenue();
        ServerOptions options = new ServerOptions();
        options.venue = new VenueConfig(demo.schedule(), LocalTime.of(9, 29, 55), demo.defaultStpMode(), demo.autoRegister(),
            demo.instruments(), demo.participants());
        options.fixPort = 0;
        options.httpPort = 0;
        options.realtime = true;
        options.speed = 10; // one wall second = ten virtual seconds
        try (LiveVenue live = LiveVenue.start(options)) {
            assertEquals(Phase.OPENING_CALL, live.query(venue -> venue.phase("DEMO")));

            // Steps without 'at' are applied at the current virtual time.
            LiveVenue.StepsResult placed = live.applySteps(Json.YAML.readTree(
                "- sell: {id: S1, by: MM, symbol: DEMO, qty: 10, price: '100.00'}"));
            assertTrue(placed.ok(), String.valueOf(placed.error()));

            // Steps with 'at' cannot work against a running clock.
            LiveVenue.StepsResult timed = live.applySteps(Json.YAML.readTree("- at: '10:00:00'"));
            assertFalse(timed.ok());
            assertTrue(timed.error().contains("realtime"), timed.error());

            // The opening auction happens on its own once 09:30:00 passes (~0.5 s of wall time).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (live.query(venue -> venue.phase("DEMO")) != Phase.CONTINUOUS && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(Phase.CONTINUOUS, live.query(venue -> venue.phase("DEMO")));
            LocalTime now = live.now();
            assertTrue(now.isAfter(LocalTime.of(9, 30)) && now.isBefore(LocalTime.of(9, 31)), now.toString());

            // The journal records the virtual time of each command, so the session replays offline.
            String journal = live.journal();
            assertTrue(journal.contains("at: \"09:29:5"), journal);
            JsonNode steps = Json.YAML.readTree(journal).get("steps");
            assertEquals("S1", steps.get(0).get("sell").get("id").asText());
        }
    }
}
