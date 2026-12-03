package com.trading.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.model.Client;
import com.trading.model.Order;
import com.trading.model.Transaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionSnapshotWriterTest {
    @TempDir
    Path tempDir;

    @Test
    void writesPositionsBeyondTheIntegerRange() throws Exception {
        Client client = new Client("A", Set.of("SGD"), false, 1);
        client.updatePosition("SIA", Integer.MAX_VALUE);
        client.updatePosition("SIA", 1);
        Path output = tempDir.resolve("large-positions.json");
        SessionSnapshotWriter.write(output.toString(), List.of(), List.of(),
            Map.of("A", client), Map.of(), Map.of());
        assertTrue(Files.readString(output).contains("\"netPosition\": 2147483648"));
    }

    @Test
    void attributedOrderIdsRoundTripThroughJsonWithoutGuessingLegacyIds() throws Exception {
        String sellId = "offer" + (char) 0 + "\"\\";
        String buyId = "bid\b\f\n\r\t/買";
        var price = new BigDecimal("32.10");
        var sell = Order.limit(sellId, "SELLER", "SIA", 100, price, Order.Side.SELL, LocalTime.NOON);
        var buy = Order.limit(buyId, "BUYER", "SIA", 100, price, Order.Side.BUY, LocalTime.NOON);
        var matched = Transaction.fromMatch(sell, buy, 100, price, LocalTime.NOON);
        var legacy = new Transaction("SELLER", "BUYER", "SIA", 100, price, LocalTime.NOON);
        var json = SessionSnapshotWriter.toJson(List.of(matched, legacy), List.of(), Map.of(), Map.of(), Map.of());
        var fills = new ObjectMapper().readTree(json).get("executions");
        assertEquals(sellId, fills.get(0).get("sellOrderId").asText());
        assertEquals(buyId, fills.get(0).get("buyOrderId").asText());
        assertFalse(fills.get(1).has("sellOrderId"));
        assertFalse(fills.get(1).has("buyOrderId"));
    }

    @Test
    void writesDeterministicMachineReadableSession() throws Exception {
        Client buyer = new Client("BUYER", Set.of("SGD"), false, 1);
        Client seller = new Client("SELLER", Set.of("SGD"), false, 1);
        buyer.updatePosition("SIA", 100);
        seller.updatePosition("SIA", -100);
        Transaction transaction = new Transaction(
            "SELLER",
            "BUYER",
            "SIA",
            100,
            new BigDecimal("32.10"),
            LocalTime.of(9, 30)
        );
        Path output = tempDir.resolve("session.json");

        SessionSnapshotWriter.write(
            output.toString(),
            List.of(transaction),
            List.of(Map.entry("bad\"id", "REJECTED-TEST")),
            Map.of("SELLER", seller, "BUYER", buyer),
            Map.of("SIA", new BigDecimal("32.10")),
            Map.of()
        );

        String json = Files.readString(output);
        assertTrue(json.contains("\"schemaVersion\": 1"));
        assertTrue(json.contains("\"price\": 32.10"));
        assertTrue(json.contains("\"orderId\": \"bad\\\"id\""));
        assertTrue(json.indexOf("\"clientId\": \"BUYER\"")
            < json.indexOf("\"clientId\": \"SELLER\""));
        assertEquals(json, Files.readString(output));
    }
}
