import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.engine.OrderMatchingEngine;
import com.trading.model.Client;
import com.trading.model.Instrument;
import com.trading.model.Order;
import com.trading.model.Transaction;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Same-source driver for comparing real engine JARs on a multi-price close.
 * Compile once against the baseline API and run against either JAR; no result is
 * emitted unless every warmup and measured sample passes the closed-form oracle.
 */
public final class AuctionPriceLevels {
    private static final String INSTRUMENT = "BENCH";
    private static final LocalTime ARRIVAL = LocalTime.of(16, 0);
    private static final LocalTime CLOSE = LocalTime.of(16, 10);

    private AuctionPriceLevels() {
    }

    public static void main(String[] args) throws Exception {
        final Configuration configuration;
        try {
            configuration = parse(args);
        } catch (IllegalArgumentException exception) {
            System.err.println(exception.getMessage());
            System.err.println("Usage: AuctionPriceLevels <orders> <levels> <warmup> <iterations> <seed>");
            System.exit(2);
            return;
        }

        // Select the existing silent configuration before the engine initializes
        // SLF4J. Console logging would both contaminate timing and corrupt JSON.
        if (AuctionPriceLevels.class.getResource("/logback-benchmark.xml") == null) {
            throw new IllegalStateException("The supplied JAR must contain logback-benchmark.xml");
        }
        System.setProperty("logback.configurationFile", "logback-benchmark.xml");
        BigDecimal clearingPrice = BigDecimal.valueOf(10_000L + configuration.levels() / 2, 2);
        int executions = configuration.orders() / 4;

        for (int sample = 0; sample < configuration.warmup(); sample++) {
            sample(configuration, clearingPrice, executions);
        }
        long[] samplesNs = new long[configuration.iterations()];
        for (int sample = 0; sample < samplesNs.length; sample++) {
            samplesNs[sample] = sample(configuration, clearingPrice, executions);
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("orders", configuration.orders());
        report.put("levels", configuration.levels());
        report.put("warmup", configuration.warmup());
        report.put("iterations", configuration.iterations());
        report.put("seed", configuration.seed());
        report.put("samplesNs", samplesNs);
        report.put("executions", executions);
        report.put("closingPrice", clearingPrice.toPlainString());
        report.put("javaVersion", System.getProperty("java.version"));
        report.put("vmName", System.getProperty("java.vm.name"));
        report.put("osName", System.getProperty("os.name"));
        report.put("osArch", System.getProperty("os.arch"));
        report.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        System.out.println(new ObjectMapper().writeValueAsString(report));
        if (System.out.checkError()) throw new IllegalStateException("Unable to write benchmark JSON");
    }

    private static Configuration parse(String[] args) {
        if (args.length != 5) throw new IllegalArgumentException("Exactly five positional arguments are required");
        Configuration configuration = new Configuration(
            Integer.parseInt(args[0]), Integer.parseInt(args[1]), Integer.parseInt(args[2]),
            Integer.parseInt(args[3]), Long.parseLong(args[4])
        );
        if (configuration.orders() <= 0) throw new IllegalArgumentException("orders must be positive");
        if (configuration.levels() < 2 || configuration.levels() % 2 != 0) {
            throw new IllegalArgumentException("levels must be even and at least 2");
        }
        if (configuration.orders() % (2L * configuration.levels()) != 0) {
            throw new IllegalArgumentException("orders must be a multiple of 2 * levels");
        }
        if (configuration.warmup() < 0) throw new IllegalArgumentException("warmup must be nonnegative");
        if (configuration.iterations() <= 0) throw new IllegalArgumentException("iterations must be positive");
        return configuration;
    }

    private static List<Order> orders(Configuration configuration) {
        int perSidePerLevel = configuration.orders() / (2 * configuration.levels());
        List<Order> orders = new ArrayList<>(configuration.orders());
        int sequence = 0;
        for (int level = 0; level < configuration.levels(); level++) {
            BigDecimal price = BigDecimal.valueOf(10_000L + level, 2);
            for (int copy = 0; copy < perSidePerLevel; copy++) {
                orders.add(Order.limit("B-" + sequence, "BUYER", INSTRUMENT, 1,
                    price, Order.Side.BUY, ARRIVAL));
                orders.add(Order.limit("S-" + sequence, "SELLER", INSTRUMENT, 1,
                    price, Order.Side.SELL, ARRIVAL));
                sequence++;
            }
        }
        Collections.shuffle(orders, new Random(configuration.seed()));
        return orders;
    }

    private static long sample(Configuration configuration, BigDecimal clearingPrice, int executions) {
        List<Order> orders = orders(configuration);
        OrderMatchingEngine engine = new OrderMatchingEngine(
            Map.of(
                "BUYER", new Client("BUYER", Set.of("USD"), false, 1),
                "SELLER", new Client("SELLER", Set.of("USD"), false, 1)
            ),
            Map.of(INSTRUMENT, new Instrument(INSTRUMENT, "USD", 1))
        );
        try {
            long started = System.nanoTime();
            engine.processOrders(orders);
            long elapsed = System.nanoTime() - started;
            verify(engine, clearingPrice, executions);
            if (elapsed <= 0) throw new IllegalStateException("Measured duration must be positive");
            return elapsed;
        } finally {
            engine.shutdown();
        }
    }

    private static void verify(OrderMatchingEngine engine, BigDecimal expectedPrice, int expectedExecutions) {
        if (!engine.getOpenPrices().isEmpty()) throw new IllegalStateException("Unexpected opening price");
        if (!engine.getRejections().isEmpty()) throw new IllegalStateException("Unexpected order rejection");
        Map<String, BigDecimal> closes = engine.getClosePrices();
        if (closes.size() != 1 || !closes.containsKey(INSTRUMENT)
            || closes.get(INSTRUMENT).compareTo(expectedPrice) != 0) {
            throw new IllegalStateException("Closing price differs from the closed-form oracle");
        }
        List<Transaction> fills = engine.getTransactions();
        if (fills.size() != expectedExecutions) {
            throw new IllegalStateException("Expected " + expectedExecutions + " executions, received " + fills.size());
        }
        for (Transaction fill : fills) {
            if (fill.getQuantity() != 1 || fill.getPrice().compareTo(expectedPrice) != 0
                || !fill.getTime().equals(CLOSE) || !fill.getInstrumentId().equals(INSTRUMENT)
                || !fill.getFromClientId().equals("SELLER") || !fill.getToClientId().equals("BUYER")) {
                throw new IllegalStateException("Execution differs from the closed-form oracle");
            }
        }
        Map<String, Client> clients = engine.getClients();
        if (clients.size() != 2
            || clients.get("BUYER").getPosition(INSTRUMENT) != expectedExecutions
            || clients.get("SELLER").getPosition(INSTRUMENT) != -expectedExecutions
            || !clients.get("BUYER").getPositions().keySet().equals(Set.of(INSTRUMENT))
            || !clients.get("SELLER").getPositions().keySet().equals(Set.of(INSTRUMENT))) {
            throw new IllegalStateException("Final positions differ from the closed-form oracle");
        }
    }

    private record Configuration(int orders, int levels, int warmup, int iterations, long seed) {
    }
}
