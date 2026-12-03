package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.csv.CSVReader;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RecordedSessionPresetTest {
    @Test
    void editableRequestPreservesEveryCsvRowInFileOrder() throws Exception {
        // Compare inputs as well as results: changing an unfilled order need
        // not change the exported session, but would invalidate this exercise.
        var preset = new ObjectMapper().readValue(
            Path.of("ui/lib/recorded-session-request.json").toFile(),
            SimulationServer.SimulationRequest.class);
        var clients = CSVReader.readClients("input_clients.csv").stream()
            .map(c -> new SimulationServer.ClientInput(c.getClientId(), List.copyOf(c.getCurrencies()),
                c.isPositionCheck(), c.getRating(), null))
            .toList();
        var instruments = CSVReader.readInstruments("input_instruments.csv").stream()
            .map(i -> new SimulationServer.InstrumentInput(i.getInstrumentId(), i.getCurrency(), i.getLotSize()))
            .toList();
        var orders = CSVReader.readOrders("input_orders.csv").stream()
            .map(o -> new SimulationServer.OrderInput(o.getTime().format(DateTimeFormatter.ISO_LOCAL_TIME),
                o.getOrderId(), o.getInstrumentId(), o.getQuantity(), o.getClientId(), o.getType().name(),
                o.isMarketOrder() ? null : o.getPrice(), o.getSide().name()))
            .toList();
        assertEquals(new SimulationServer.SimulationRequest(clients, instruments, orders), preset);
    }
}
