package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicitly opt-in, IPv4-loopback-only host for the auction evidence lab. */
public final class AuctionLabServer {
    private static final String ROOT = "/auction-lab/";
    private static final String RUN_PATH = ROOT + "run";
    private static final String RUN_VIEW_PATH = ROOT + "run-view";
    private static final String MODE_PATH = ROOT + "mode.json";
    private static final Map<String, String> STATIC_TYPES = Map.of(
        ROOT + "index.html", "text/html; charset=utf-8",
        ROOT + "lab.js", "text/javascript; charset=utf-8",
        ROOT + "style.css", "text/css; charset=utf-8",
        ROOT + "examples.json", "application/json; charset=utf-8"
    );
    private static final byte[] LIVE_MODE = "{\"mode\":\"live\"}".getBytes(StandardCharsets.UTF_8);
    private static final ObjectWriter VIEW_JSON = viewWriter();

    private AuctionLabServer() {
    }

    private static ObjectWriter viewWriter() {
        SimpleModule prices = new SimpleModule();
        prices.addSerializer(BigDecimal.class, ToStringSerializer.instance);
        return new ObjectMapper().registerModule(prices).writerWithDefaultPrettyPrinter();
    }

    /** Starts a background host; HttpServer keeps the application alive until shutdown. */
    public static int run(String[] args, PrintStream stdout, PrintStream stderr) {
        if (args.length > 1 || (args.length == 1 && !args[0].matches("[0-9]{1,5}"))) {
            stderr.println("Usage: java -jar limitforge.jar --auction-lab [PORT]");
            return 2;
        }
        int port = args.length == 0 ? 0 : Integer.parseInt(args[0]);
        if (port > 65_535) {
            stderr.println("Usage: java -jar limitforge.jar --auction-lab [PORT]");
            return 2;
        }
        RunningServer server = null;
        try {
            server = create(port);
            RunningServer running = server;
            Runtime.getRuntime().addShutdownHook(new Thread(running::close, "auction-lab-shutdown"));
            server.start();
            stdout.println(server.origin() + ROOT + "index.html");
            if (stdout.checkError()) {
                server.close();
                stderr.println("OUTPUT_ERROR: Unable to write auction lab URL");
                return 1;
            }
            return 0;
        } catch (IOException | RuntimeException exception) {
            if (server != null) server.close();
            stderr.println("SERVER_ERROR: Unable to start auction lab");
            return 1;
        }
    }

    static RunningServer create(int port) throws IOException {
        // A literal address avoids DNS and deliberately ignores api.bind.
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        HttpServer server = HttpServer.create(new InetSocketAddress(loopback, port), 0);
        ExecutorService executor = Executors.newFixedThreadPool(
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()))
        );
        String authority = authorityFor(server.getAddress().getPort());
        server.createContext("/", exchange -> handle(exchange, authority));
        server.setExecutor(executor);
        return new RunningServer(server, executor, "http://" + authority);
    }

    static String authorityFor(int port) {
        // Browsers omit the default HTTP port from both Host and Origin.
        return port == 80 ? "127.0.0.1" : "127.0.0.1:" + port;
    }

    private static void handle(HttpExchange exchange, String authority) throws IOException {
        try {
            securityHeaders(exchange);
            if (!singleHeaderEquals(exchange, "Host", authority)) {
                SimulationServer.error(exchange, 400, "INVALID_HOST", "Use the printed loopback URL");
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            if (exchange.getRequestURI().isAbsolute() || exchange.getRequestURI().getRawQuery() != null) {
                SimulationServer.error(exchange, 404, "NOT_FOUND", "Route not found");
                return;
            }
            if (RUN_PATH.equals(path) || RUN_VIEW_PATH.equals(path)) {
                if (!method(exchange, "POST")) return;
                List<String> origins = exchange.getRequestHeaders().get("Origin");
                if (origins != null && !singleHeaderEquals(exchange, "Origin", "http://" + authority)) {
                    SimulationServer.error(exchange, 403, "FORBIDDEN_ORIGIN", "Origin must match the auction lab");
                    return;
                }
                SimulationServer.requireJson(exchange);
                byte[] input = SimulationServer.readBounded(exchange.getRequestBody());
                byte[] response = RUN_VIEW_PATH.equals(path)
                    ? VIEW_JSON.writeValueAsBytes(SimulationServer.auctionReport(input))
                    : SimulationServer.explainAuctions(input);
                SimulationServer.writeJson(exchange, 200, response);
                return;
            }
            if (MODE_PATH.equals(path)) {
                if (method(exchange, "GET")) SimulationServer.writeJson(exchange, 200, LIVE_MODE);
                return;
            }
            String contentType = STATIC_TYPES.get(path);
            if (contentType == null) {
                SimulationServer.error(exchange, 404, "NOT_FOUND", "Route not found");
                return;
            }
            if (!method(exchange, "GET")) return;
            // Only the four exact classpath resources above can ever be opened.
            try (InputStream input = AuctionLabServer.class.getResourceAsStream(path)) {
                if (input == null) {
                    SimulationServer.error(exchange, 404, "NOT_FOUND", "Lab resource is unavailable");
                    return;
                }
                byte[] body = input.readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        } catch (SimulationServer.RequestException exception) {
            SimulationServer.error(exchange, exception.status(), exception.code(), exception.getMessage());
        } catch (Exception exception) {
            SimulationServer.error(exchange, 500, "INTERNAL_ERROR", "Simulation failed");
        } finally {
            exchange.close();
        }
    }

    private static boolean method(HttpExchange exchange, String expected) throws IOException {
        if (expected.equals(exchange.getRequestMethod())) return true;
        exchange.getResponseHeaders().set("Allow", expected);
        SimulationServer.error(exchange, 405, "METHOD_NOT_ALLOWED", "Expected " + expected);
        return false;
    }

    private static boolean singleHeaderEquals(HttpExchange exchange, String name, String expected) {
        List<String> values = exchange.getRequestHeaders().get(name);
        return values != null && values.size() == 1 && expected.equals(values.get(0));
    }

    private static void securityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("Cross-Origin-Resource-Policy", "same-origin");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; "
                + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
    }

    static final class RunningServer implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor;
        private final String origin;
        private final AtomicBoolean closed = new AtomicBoolean();

        private RunningServer(HttpServer server, ExecutorService executor, String origin) {
            this.server = server;
            this.executor = executor;
            this.origin = origin;
        }

        void start() {
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String origin() {
            return origin;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                server.stop(0);
                executor.shutdownNow();
            }
        }
    }
}
