package limitforge.scenario;

import java.nio.file.Path;
import java.util.List;
import limitforge.core.VenueConfig;

/** A venue configuration plus a timeline of commands and expectations. */
public record Scenario(String name, String description, VenueConfig config, List<Step> steps, Path source) {
    public Scenario {
        steps = List.copyOf(steps);
    }
}
