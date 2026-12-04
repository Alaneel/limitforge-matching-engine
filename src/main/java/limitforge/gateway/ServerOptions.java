package limitforge.gateway;

import java.math.BigDecimal;
import java.time.LocalTime;
import limitforge.core.Instrument;
import limitforge.core.VenueConfig;

/** Settings for {@code limitforge serve}. Ports of 0 pick free ports. */
public final class ServerOptions {
    public VenueConfig venue;
    public String bind = "127.0.0.1";
    public int fixPort = 9876;
    public int httpPort = 8080;
    /** When false (default) virtual time only moves when a client asks. */
    public boolean realtime;
    /** Virtual time at server start (overrides the venue's start time). */
    public LocalTime start;
    /** Realtime clock speed: 60 means one wall-clock second is one virtual minute. */
    public double speed = 1.0;
    /** Cancel a participant's working orders when its FIX session logs out. */
    public boolean cancelOnDisconnect = true;
    public String senderCompId = "LIMITFORGE";

    /** A small venue used when no configuration is given. */
    public static VenueConfig demoVenue() {
        return VenueConfig.builder()
            .instrument(new Instrument("DEMO", new BigDecimal("0.01"), 1, "USD", new BigDecimal("100.00"),
                new BigDecimal("10")))
            .startTime(LocalTime.of(8, 0))
            .build();
    }
}
