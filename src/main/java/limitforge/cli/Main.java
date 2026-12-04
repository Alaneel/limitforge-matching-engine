package limitforge.cli;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.stream.Stream;
import limitforge.core.Event;
import limitforge.core.InstrumentStats;
import limitforge.core.OrderView;
import limitforge.core.VenueConfig;
import limitforge.gateway.LiveVenue;
import limitforge.gateway.ServerOptions;
import limitforge.scenario.EventText;
import limitforge.scenario.Explainer;
import limitforge.scenario.Json;
import limitforge.scenario.Scenario;
import limitforge.scenario.ScenarioException;
import limitforge.scenario.ScenarioParser;
import limitforge.scenario.ScenarioRunner;

/** Command-line entry point: {@code limitforge test|run|explain|serve}. */
public final class Main {
    /** From the jar manifest (the Maven project version); "dev" when run from classes. */
    public static final String VERSION = java.util.Objects.requireNonNullElse(
        Main.class.getPackage().getImplementationVersion(), "dev");
    private static final String USAGE = """
        LimitForge %s — a deterministic exchange for testing trading software

        Usage:
          limitforge test <scenario.yaml|dir>... [--junit report.xml]
              Run scenarios and check their expectations.
              Exit code 0 all passed, 1 an expectation failed, 2 a scenario file is invalid.
          limitforge run <scenario.yaml> [--json]
              Print every event the scenario produces (text, or JSON lines).
          limitforge explain <scenario.yaml> <clOrdId>
              Tell the story of one order: fills, amendments, auctions, and why it is (not) filled.
          limitforge serve [--venue venue.yaml] [--fix-port 9876] [--http-port 8080]
                           [--clock manual|realtime] [--start HH:MM:SS] [--speed N]
                           [--date YYYY-MM-DD] [--drop-copy SESSION[=PARTICIPANT,...]]...
              Run a live venue: FIX 4.4/4.2 order entry plus an HTTP control API.
              --date is the first trading day's date in FIX messages (default today, UTC);
              later days skip weekends and the venue's holidays.
              A drop copy session receives copies of the execution reports of the listed
              participants (all if none are listed).

        Scenario format and examples: https://github.com/Alaneel/limitforge-matching-engine
        """;

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0 || args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
            out.print(String.format(USAGE, VERSION));
            return args.length == 0 ? 2 : 0;
        }
        try {
            return switch (args[0]) {
                case "test" -> test(rest(args), out);
                case "run" -> runScenario(rest(args), out);
                case "explain" -> explain(rest(args), out);
                case "serve" -> serve(rest(args), out);
                case "version", "--version" -> {
                    out.println("limitforge " + VERSION);
                    yield 0;
                }
                default -> {
                    err.println("Unknown command '" + args[0] + "'.");
                    err.print(String.format(USAGE, VERSION));
                    yield 2;
                }
            };
        } catch (ScenarioException | UsageException e) {
            err.println("error: " + e.getMessage());
            return 2;
        }
    }

    // ------------------------------------------------------------------ test

    private static int test(List<String> args, PrintStream out) {
        Path junit = null;
        List<Path> files = new ArrayList<>();
        Set<Path> explicit = new java.util.HashSet<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--junit")) {
                if (++i >= args.size()) throw new UsageException("--junit needs a file name");
                junit = Path.of(args.get(i));
            } else {
                Path path = Path.of(arg);
                if (Files.isRegularFile(path)) explicit.add(path);
                files.addAll(discover(path));
            }
        }
        if (files.isEmpty()) throw new UsageException("no scenario files found; pass files or directories");

        out.println("LimitForge " + VERSION + " — " + files.size() + " scenario" + (files.size() == 1 ? "" : "s"));
        out.println();
        List<ScenarioRunner.Result> results = new ArrayList<>();
        List<String[]> parseErrors = new ArrayList<>();
        int passed = 0;
        int skipped = 0;
        for (Path file : files) {
            String skip = explicit.contains(file) ? null : skipReason(file);
            if (skip != null) {
                out.println("  SKIP  " + file + "  (" + skip + ")");
                skipped++;
                continue;
            }
            Scenario scenario;
            try {
                scenario = ScenarioParser.parse(file);
            } catch (ScenarioException e) {
                out.println("  ERROR " + file);
                out.println("        " + e.getMessage());
                parseErrors.add(new String[] {file.toString(), e.getMessage()});
                continue;
            }
            ScenarioRunner.Result result = ScenarioRunner.run(scenario);
            results.add(result);
            String timing = String.format("%d expectations, %.1f ms", result.expectations(), result.nanos() / 1e6);
            if (result.passed()) {
                passed++;
                out.println("  PASS  " + file + "  " + scenario.name() + "  (" + timing + ")");
                continue;
            }
            out.println("  FAIL  " + file + "  " + scenario.name());
            if (result.error() != null) out.println("        " + result.error());
            for (ScenarioRunner.Failure failure : result.failures()) {
                out.println("        " + failure.headline());
                for (String line : failure.explanation()) out.println("            " + line);
            }
            out.println();
        }
        out.println();
        int failed = results.size() - passed;
        out.println(passed + " passed, " + failed + " failed" + (parseErrors.isEmpty() ? "" : ", " + parseErrors.size() + " invalid")
            + (skipped == 0 ? "" : ", " + skipped + " skipped"));
        if (results.isEmpty() && parseErrors.isEmpty()) throw new UsageException("no scenarios to run");
        if (junit != null) JUnitReport.write(junit, results, parseErrors);
        if (!parseErrors.isEmpty()) return 2;
        return failed == 0 ? 0 : 1;
    }

    static List<Path> discover(Path path) {
        if (!Files.exists(path)) throw new UsageException(path + " does not exist");
        if (Files.isRegularFile(path)) return List.of(path);
        try (Stream<Path> walk = Files.walk(path)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".yml"))
                .sorted()
                .toList();
        } catch (IOException e) {
            throw new UsageException("cannot read " + path + ": " + e.getMessage());
        }
    }

    private static final Set<String> SCENARIO_KEYS = Set.of("name", "description", "venue", "instruments", "participants", "flows", "steps");

    /**
     * Why a YAML file found in a directory is not a scenario to run, or null if it should be run.
     * Anything that looks even partly like a scenario is run, so a typo is reported, not skipped.
     */
    static String skipReason(Path file) {
        JsonNode root;
        try {
            root = Json.YAML.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return null; // let the parser report it
        }
        if (root == null || !root.isObject()) return null;
        boolean overlaps = false;
        for (Iterator<String> it = root.fieldNames(); it.hasNext(); ) overlaps |= SCENARIO_KEYS.contains(it.next());
        if (!overlaps) return "not a LimitForge file";
        if (!root.has("steps") && SCENARIO_KEYS.containsAll(fieldNames(root))) return "venue file without steps";
        return null;
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ------------------------------------------------------------------ run / explain

    private static int runScenario(List<String> args, PrintStream out) {
        boolean json = args.remove("--json");
        if (args.size() != 1) throw new UsageException("usage: limitforge run <scenario.yaml> [--json]");
        Scenario scenario = ScenarioParser.parse(Path.of(args.get(0)));
        ScenarioRunner.Result result = ScenarioRunner.run(scenario);
        for (Event event : result.venue().events()) {
            out.println(json ? Json.write(Json.event(event)) : EventText.line(event));
        }
        if (!json) {
            out.println();
            for (String symbol : result.venue().symbols()) {
                InstrumentStats stats = result.venue().stats(symbol);
                out.println(symbol + ": open " + text(stats.openPrice()) + ", close " + text(stats.closePrice()) + ", high "
                    + text(stats.high()) + ", low " + text(stats.low()) + ", volume " + stats.volume() + ", vwap "
                    + text(stats.vwap()));
            }
            for (Map.Entry<String, Map<String, Long>> entry : result.venue().allPositions().entrySet()) {
                out.println("position " + entry.getKey() + ": " + entry.getValue());
            }
            if (result.expectations() > 0) {
                out.println(result.passed() ? "all " + result.expectations() + " expectations met"
                    : (result.error() != null ? result.error() : result.failures().size() + " expectation(s) failed; run 'limitforge test' for details"));
            }
        }
        return result.error() == null ? 0 : 1;
    }

    private static int explain(List<String> args, PrintStream out) {
        if (args.size() != 2) throw new UsageException("usage: limitforge explain <scenario.yaml> <clOrdId>");
        Scenario scenario = ScenarioParser.parse(Path.of(args.get(0)));
        ScenarioRunner.Result result = ScenarioRunner.run(scenario);
        String id = args.get(1);
        List<OrderView> matches = new ArrayList<>();
        for (String participant : result.venue().participantIds()) {
            int slash = id.indexOf('/');
            if (slash > 0 && !id.substring(0, slash).equals(participant)) continue;
            OrderView order = result.venue().order(participant, slash > 0 ? id.substring(slash + 1) : id);
            if (order != null) matches.add(order);
        }
        if (matches.isEmpty()) {
            for (Event event : result.venue().events()) {
                if (event instanceof Event.OrderRejected rejected && id.equals(rejected.clOrdId())) {
                    out.println(id + ": rejected at " + Json.time(event.time()) + " — " + rejected.code() + ": " + rejected.text());
                    return 0;
                }
            }
            throw new UsageException("no order with client order id " + id);
        }
        for (OrderView order : matches) {
            for (String line : Explainer.explain(result.venue(), order)) out.println(line);
        }
        return 0;
    }

    // ------------------------------------------------------------------ serve

    private static int serve(List<String> args, PrintStream out) {
        ServerOptions options = new ServerOptions();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            String value = i + 1 < args.size() ? args.get(i + 1) : null;
            try {
                switch (arg) {
                    case "--venue" -> { options.venue = ScenarioParser.parseVenue(Path.of(need(arg, value))); i++; }
                    case "--fix-port" -> { options.fixPort = Integer.parseInt(need(arg, value)); i++; }
                    case "--http-port" -> { options.httpPort = Integer.parseInt(need(arg, value)); i++; }
                    case "--clock" -> { options.realtime = need(arg, value).equals("realtime"); i++; }
                    case "--start" -> { options.start = LocalTime.parse(need(arg, value)); i++; }
                    case "--speed" -> { options.speed = Double.parseDouble(need(arg, value)); i++; }
                    case "--bind" -> { options.bind = need(arg, value); i++; }
                    case "--drop-copy" -> { options.addDropCopy(need(arg, value)); i++; }
                    case "--date" -> { options.date = java.time.LocalDate.parse(need(arg, value)); i++; }
                    default -> throw new UsageException("unknown option " + arg);
                }
            } catch (IllegalArgumentException | java.time.format.DateTimeParseException e) {
                throw new UsageException(arg + ": " + e.getMessage());
            }
        }
        if (options.venue == null) options.venue = ServerOptions.demoVenue();
        if (options.start != null) {
            VenueConfig v = options.venue;
            options.venue = v.withStartTime(options.start);
        }
        if (options.date != null && !options.venue.calendar().isTradingDate(options.date)) {
            throw new UsageException("--date " + options.date + " is not a trading day (a weekend day or one of the venue's holidays)");
        }
        LiveVenue live = LiveVenue.start(options);
        out.println("LimitForge " + VERSION + " serving " + String.join(", ", live.symbols()));
        out.println("  FIX 4.4/4.2 acceptor  " + options.bind + ":" + live.fixPort() + "  (SenderCompID=LIMITFORGE; your SenderCompID is your participant id)");
        out.println("  HTTP control API  http://" + options.bind + ":" + live.httpPort() + "/");
        out.println("  clock             " + (options.realtime ? "realtime ×" + options.speed : "manual (POST /clock to move it)")
            + ", now " + Json.time(live.now()) + " on " + options.venue.calendar().firstDate() + " (trading day 1)");
        Runtime.getRuntime().addShutdownHook(new Thread(live::close));
        live.awaitShutdown();
        return 0;
    }

    private static String need(String option, String value) {
        if (value == null) throw new UsageException(option + " needs a value");
        return value;
    }

    private static List<String> rest(String[] args) {
        List<String> out = new ArrayList<>();
        for (int i = 1; i < args.length; i++) out.add(args[i]);
        return out;
    }

    private static String text(Object value) {
        return value == null ? "—" : value instanceof java.math.BigDecimal d ? d.toPlainString() : value.toString();
    }

    static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
