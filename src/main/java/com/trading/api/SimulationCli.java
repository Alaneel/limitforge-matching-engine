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
        if (args.length != 1 || args[0].isBlank()) {
            stderr.println("Usage: java -jar limitforge.jar --simulate FILE");
            return 2;
        }
        try (InputStream input = Files.newInputStream(Path.of(args[0]))) {
            byte[] response = SimulationServer.simulateJson(input);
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
        } catch (InvalidPathException | IOException exception) {
            stderr.println("INPUT_ERROR: Unable to read simulation file");
            return 2;
        } catch (RuntimeException exception) {
            stderr.println("INTERNAL_ERROR: Simulation failed");
            return 1;
        }
    }
}
