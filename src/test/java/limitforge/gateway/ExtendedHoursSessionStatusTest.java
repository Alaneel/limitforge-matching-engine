package limitforge.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalTime;
import limitforge.core.Phase;
import limitforge.core.Schedule;
import limitforge.gateway.GatewayEndToEndTest.FixClient;
import org.junit.jupiter.api.Test;
import quickfix.Message;
import quickfix.field.MsgType;

/** TradingSessionStatus on a venue with a pre-market (4:00) and a post-market (to 20:00) session. */
class ExtendedHoursSessionStatusTest {

    private static LiveVenue start(LocalTime startTime) {
        ServerOptions options = new ServerOptions();
        options.venue = limitforge.core.VenueConfig.builder()
            .instrument(ServerOptions.demoVenue().instruments().get(0))
            .startTime(startTime)
            .schedule(new Schedule(LocalTime.of(9, 30), LocalTime.of(16, 0), LocalTime.of(16, 5),
                LocalTime.of(4, 0), LocalTime.of(20, 0)))
            .build();
        options.date = java.time.LocalDate.of(2027, 1, 5);
        options.fixPort = 0;
        options.httpPort = 0;
        return LiveVenue.start(options);
    }

    private static Message subscribe(FixClient client) throws Exception {
        Message subscribe = new quickfix.fix44.TradingSessionStatusRequest();
        subscribe.setString(335, "TS1");
        subscribe.setChar(263, '1');
        client.send(subscribe);
        return client.next(MsgType.TRADING_SESSION_STATUS);
    }

    private static void steps(LiveVenue live, String json) throws Exception {
        LiveVenue.StepsResult result = live.applySteps(limitforge.scenario.Json.JSON.readTree(json));
        if (result.error() != null) throw new AssertionError(result.error());
    }

    @Test
    void aLevel3HaltClosesTheSessionAtTheCloseWithNoPostMarket() throws Exception {
        LiveVenue live = start(LocalTime.of(8, 0));
        FixClient client = null;
        try {
            steps(live, "[{\"at\": \"10:00:00\"}]");
            client = new FixClient("L3", live.fixPort(), "FIX.4.4");
            assertEquals(2, subscribe(client).getInt(340));
            steps(live, "[{\"marketWideHalt\": 3}]");
            assertEquals(1, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340));
            steps(live, "[{\"at\": \"16:06:00\"}]");
            assertEquals(3, client.next(MsgType.TRADING_SESSION_STATUS).getInt(340), "closed at the close");
            assertEquals(Phase.CLOSED, live.query(v -> v.sessionPhase()));
        } finally {
            if (client != null) client.close();
            live.close();
        }
    }

    @Test
    void theSessionStartsWithThePreMarketSessionWhenTheVenueStartsEarlier() throws Exception {
        LiveVenue live = start(LocalTime.of(3, 30));
        FixClient client = null;
        try {
            client = new FixClient("TS341", live.fixPort(), "FIX.4.4");
            Message status = subscribe(client);
            assertEquals(3, status.getInt(340), "closed before the pre-market session");
            assertEquals(java.time.LocalDateTime.of(2027, 1, 5, 4, 0), status.getUtcTimeStamp(341));
        } finally {
            if (client != null) client.close();
            live.close();
        }
    }
}
