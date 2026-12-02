package com.trading.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/** Offline adapter for the same bounded JSON batch operation as the HTTP API. */
public final class SimulationCli {
    private SimulationCli() {
    }

    /**
     * Runs one JSON file. The argument array contains only the file name, not
     * the application's {@code --simulate} flag. Caller-owned streams stay open.
     * Returns 0 for a completed batch, 2 for input errors, or 1 for engine errors.
     */
    public static int run(String[] args, PrintStream stdout, PrintStream stderr) {
        return runSingle(args, stdout, stderr, false);
    }

    public static int explainAuctions(String[] args, PrintStream stdout, PrintStream stderr) {
        return runSingle(args, stdout, stderr, true);
    }

    private static int runSingle(String[] args, PrintStream stdout, PrintStream stderr, boolean explain) {
        if (args.length != 1 || args[0].isBlank()) {
            stderr.println("Usage: java -jar limitforge.jar " + (explain ? "--explain-auctions" : "--simulate") + " FILE");
            return 2;
        }
        final byte[] body;
        try (InputStream input = Files.newInputStream(Path.of(args[0]))) {
            body = SimulationServer.readBounded(input);
        } catch (SimulationServer.RequestException exception) {
            stderr.println(exception.code() + ": " + exception.getMessage());
            return 2;
        } catch (InvalidPathException | IOException exception) {
            stderr.println("INPUT_ERROR: Unable to read simulation file");
            return 2;
        }
        try {
            byte[] response = explain ? SimulationServer.explainAuctions(body) : SimulationServer.simulateJson(body);
            stdout.write(response, 0, response.length);
            stdout.println();
            if (stdout.checkError()) {
                stderr.println("OUTPUT_ERROR: Unable to write simulation result");
                return 1;
            }
            return 0;
        } catch (SimulationServer.RequestException exception) {
            stderr.println(exception.code() + ": " + exception.getMessage());
            return 2;
        } catch (IOException | RuntimeException exception) {
            stderr.println("INTERNAL_ERROR: Simulation failed");
            return 1;
        }
    }

    /**
     * Compares two independently simulated JSON files. Input errors identify
     * their BEFORE or AFTER side; no output is written until both runs and the
     * complete comparison report have succeeded. Caller-owned streams stay open.
     */
    public static int runCompare(String[] args, PrintStream stdout, PrintStream stderr) {
        if (args.length != 2 || args[0].isBlank() || args[1].isBlank()) {
            stderr.println("Usage: java -jar limitforge.jar --compare BEFORE AFTER");
            return 2;
        }
        try {
            Scenario before = readAndSimulate(args[0], "BEFORE");
            Scenario after = readAndSimulate(args[1], "AFTER");
            byte[] report = SimulationComparison.report(
                before.input(), after.input(), before.output(), after.output()
            );
            stdout.write(report, 0, report.length);
            stdout.println();
            if (stdout.checkError()) {
                stderr.println("OUTPUT_ERROR: Unable to write comparison result");
                return 1;
            }
            return 0;
        } catch (ComparisonInputException exception) {
            stderr.println(exception.getMessage());
            return 2;
        } catch (IOException | RuntimeException exception) {
            stderr.println("INTERNAL_ERROR: Comparison failed");
            return 1;
        }
    }

    private static Scenario readAndSimulate(String file, String side) throws IOException {
        final byte[] body;
        try (InputStream input = Files.newInputStream(Path.of(file))) {
            body = SimulationServer.readBounded(input);
        } catch (SimulationServer.RequestException exception) {
            throw new ComparisonInputException(side, exception.code(), exception.getMessage());
        } catch (InvalidPathException | IOException exception) {
            throw new ComparisonInputException(side, "INPUT_ERROR", "Unable to read simulation file");
        }
        try {
            return new Scenario(body, SimulationServer.simulateJson(body));
        } catch (SimulationServer.RequestException exception) {
            throw new ComparisonInputException(side, exception.code(), exception.getMessage());
        }
    }

    private record Scenario(byte[] input, byte[] output) {
    }

    private static final class ComparisonInputException extends RuntimeException {
        private ComparisonInputException(String side, String code, String message) {
            super(side + " " + code + ": " + message);
        }
    }
}
