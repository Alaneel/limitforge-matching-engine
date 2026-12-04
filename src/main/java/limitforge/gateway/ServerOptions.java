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
    /** First trading date (overrides the venue file's {@code date}); null for the venue's, or today. */
    public java.time.LocalDate date;
    /** Cancel a participant's working orders when its FIX session logs out. */
    public boolean cancelOnDisconnect = true;
    public String senderCompId = "LIMITFORGE";
    /**
     * Drop copy sessions: session id → the participants whose execution reports it receives a
     * copy of (empty = every participant). A drop copy session logs on like any other.
     */
    public java.util.Map<String, java.util.Set<String>> dropCopies = new java.util.LinkedHashMap<>();

    /** Parses {@code RISK} (copies of everyone) or {@code DESK=ALGO1,ALGO2} and adds it to {@link #dropCopies}. */
    public void addDropCopy(String spec) {
        int eq = spec.indexOf('=');
        String session = (eq < 0 ? spec : spec.substring(0, eq)).trim();
        if (session.isEmpty()) throw new IllegalArgumentException("drop copy: name the session, e.g. RISK or DESK=ALGO1,ALGO2");
        java.util.Set<String> covered = new java.util.TreeSet<>();
        if (eq >= 0) {
            for (String id : spec.substring(eq + 1).split(",")) if (!id.isBlank()) covered.add(id.trim());
            if (covered.isEmpty()) throw new IllegalArgumentException("drop copy " + session + ": list participants after '='");
        }
        dropCopies.put(session, covered);
    }

    /** A small venue used when no configuration is given. */
    public static VenueConfig demoVenue() {
        return VenueConfig.builder()
            .instrument(new Instrument("DEMO", new BigDecimal("0.01"), 1, "USD", new BigDecimal("100.00"),
                new BigDecimal("10")))
            .startTime(LocalTime.of(8, 0))
            .build();
    }
}
