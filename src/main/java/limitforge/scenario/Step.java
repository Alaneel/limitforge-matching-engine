package limitforge.scenario;

import java.time.LocalTime;

/**
 * @param number  1-based position in the scenario file
 * @param at      virtual time to advance to before the command, or null to stay at the current time
 * @param command the action, or null for a step that only advances time
 */
public record Step(int number, LocalTime at, Command command) {
}
