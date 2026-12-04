package limitforge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import limitforge.gateway.GatewayEndToEndTest.FixClient;
import org.junit.jupiter.api.Test;
import quickfix.Message;
import quickfix.field.MsgType;

/** The embedded API as a user's JUnit test would use it. */
class TestVenueTest {
    @Test
    void aJavaTestCanDriveTheVenueAndItsFixClient() throws Exception {
        try (TestVenue venue = TestVenue.start(Path.of("examples/self-trade-prevention.yaml"))) {
            venue.advanceTo("10:01:00");
            venue.step("sell: {id: S1, by: MM, symbol: XYZ, qty: 100, price: '10.00'}");

            FixClient oms = new FixClient("MY-OMS", venue.fixPort());
            try {
                oms.send(limitforge.gateway.GatewayEndToEndTest.newOrder("XYZ", "ORD-1", '1', 100, "10.00"));
                Message ack = oms.next(MsgType.EXECUTION_REPORT);
                assertEquals('0', ack.getChar(150));
                assertEquals('F', oms.next(MsgType.EXECUTION_REPORT).getChar(150));
            } finally {
                oms.close();
            }

            venue.expect("orders: {MY-OMS/ORD-1: FILLED, S1: FILLED}");
            AssertionError failure = assertThrows(AssertionError.class, () -> venue.expect("orders: {S1: NEW}"));
            assertTrue(failure.getMessage().contains("orders.S1.status — expected NEW, got FILLED"), failure.getMessage());
            assertTrue(failure.getMessage().contains("filled 100 @ 10.00 against MY-OMS"), failure.getMessage());
            long volume = venue.query(v -> v.stats("XYZ").volume());
            assertEquals(100, volume);
            assertTrue(venue.journal().contains("id: \"ORD-1\""));
        }
    }
}
