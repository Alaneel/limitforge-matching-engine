package limitforge.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {
    @TempDir
    Path dir;

    private record Output(int code, String out, String err) {
    }

    private static Output cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Output(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void testCommandPassesExamplesAndWritesJUnit() throws Exception {
        Path report = dir.resolve("report.xml");
        Output result = cli("test", "examples", "--junit", report.toString());
        assertEquals(0, result.code(), result.out() + result.err());
        assertTrue(result.out().contains("0 failed"), result.out());
        String xml = Files.readString(report);
        assertTrue(xml.contains("failures=\"0\""), xml);
    }

    @Test
    void failingScenarioExitsOneAndBrokenFileExitsTwo() throws Exception {
        Path failing = dir.resolve("failing.yaml");
        Files.writeString(failing, Files.readString(Path.of("examples/self-trade-prevention.yaml"))
            .replace("orders: {B1: CANCELLED, S1: NEW}", "orders: {B1: FILLED, S1: NEW}"));
        Output failed = cli("test", failing.toString());
        assertEquals(1, failed.code());
        assertTrue(failed.out().contains("orders.B1.status — expected FILLED, got CANCELLED"), failed.out());

        Path broken = dir.resolve("broken.yaml");
        Files.writeString(broken, "name: x\nsteps:\n  - buy: {id: [}\n");
        Output error = cli("test", broken.toString());
        assertEquals(2, error.code(), error.out() + error.err());
    }

    @Test
    void explainTellsTheStoryOfAnOrder() {
        Output result = cli("explain", "examples/code-to-connect-sample.yaml", "C2");
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("INSUFFICIENT_POSITION"), result.out());
    }

    @Test
    void badServeOptionsAreUsageErrorsNotCrashes() {
        for (String[] args : List.of(new String[] {"serve", "--drop-copy", "=A"}, new String[] {"serve", "--drop-copy", "RISK="},
            new String[] {"serve", "--fix-port", "abc"}, new String[] {"serve", "--start", "25:00"})) {
            Output result = cli(args);
            assertEquals(2, result.code(), String.join(" ", args) + ": " + result.out() + result.err());
            assertTrue(result.err().contains(args[1]), result.err());
        }
    }

    @Test
    void unknownCommandShowsUsage() {
        Output result = cli("frobnicate");
        assertEquals(2, result.code());
        assertTrue((result.out() + result.err()).contains("limitforge test"), result.out() + result.err());
    }

    @Test
    void directoriesReportTyposAndListSkippedFiles() throws Exception {
        Path good = dir.resolve("good.yaml");
        Files.copy(Path.of("examples/self-trade-prevention.yaml"), good);
        Files.writeString(dir.resolve("typo.yaml"), "name: x\ninstruments: [XYZ]\nstep:\n  - buy: {id: B1, by: A, qty: 1, price: 1}\n");
        Files.writeString(dir.resolve("venue.yaml"), "instruments: [XYZ]\n");
        Files.writeString(dir.resolve("other.yml"), "services: {}\n");
        Output result = cli("test", dir.toString());
        assertEquals(2, result.code(), result.out());
        assertTrue(result.out().contains("ERROR " + dir.resolve("typo.yaml")), result.out());
        assertTrue(result.out().contains("SKIP  " + dir.resolve("venue.yaml") + "  (venue file without steps)"), result.out());
        assertTrue(result.out().contains("SKIP  " + dir.resolve("other.yml") + "  (not a LimitForge file)"), result.out());
        assertTrue(result.out().contains("1 passed, 0 failed, 1 invalid, 2 skipped"), result.out());
    }
}
