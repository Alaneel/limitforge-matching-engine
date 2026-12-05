package limitforge.core;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Static venue configuration.
 *
 * @param startTime           virtual time at which the session starts
 * @param defaultStpMode      self-trade prevention used when neither the order nor the participant sets one
 * @param autoRegister        accept orders from participants that are not configured (with default settings)
 * @param calendar            the dates of the trading days
 * @param circuitBreakerIndex the instrument whose decline from its previous close triggers
 *                            market-wide circuit breaker halts; null for none
 * @param auctionCutoffs      entry and cancel cutoffs for at-the-open and at-the-close orders
 * @param priceProtection     market order collars and limit order price protection
 * @param replays             recorded market data played into instruments as background flow
 */
public record VenueConfig(
    Schedule schedule,
    LocalTime startTime,
    StpMode defaultStpMode,
    boolean autoRegister,
    List<Instrument> instruments,
    List<Participant> participants,
    List<Flow> flows,
    TradingCalendar calendar,
    String circuitBreakerIndex,
    AuctionCutoffs auctionCutoffs,
    PriceProtection priceProtection,
    List<Replay> replays
) {
    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants, List<Flow> flows,
                       TradingCalendar calendar, String circuitBreakerIndex, AuctionCutoffs auctionCutoffs,
                       PriceProtection priceProtection) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, calendar,
            circuitBreakerIndex, auctionCutoffs, priceProtection, null);
    }

    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants, List<Flow> flows,
                       TradingCalendar calendar, String circuitBreakerIndex, AuctionCutoffs auctionCutoffs) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, calendar,
            circuitBreakerIndex, auctionCutoffs, null);
    }

    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants, List<Flow> flows,
                       TradingCalendar calendar, String circuitBreakerIndex) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, calendar,
            circuitBreakerIndex, null);
    }

    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants, List<Flow> flows,
                       TradingCalendar calendar) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, calendar, null);
    }

    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, List.of());
    }

    public VenueConfig(Schedule schedule, LocalTime startTime, StpMode defaultStpMode, boolean autoRegister,
                       List<Instrument> instruments, List<Participant> participants, List<Flow> flows) {
        this(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, null);
    }

    public VenueConfig {
        schedule = schedule == null ? Schedule.DEFAULT : schedule;
        startTime = startTime == null ? LocalTime.of(8, 0) : startTime;
        defaultStpMode = defaultStpMode == null ? StpMode.NONE : defaultStpMode;
        instruments = List.copyOf(Objects.requireNonNull(instruments, "instruments"));
        participants = participants == null ? List.of() : List.copyOf(participants);
        flows = flows == null ? List.of() : List.copyOf(flows);
        replays = replays == null ? List.of() : List.copyOf(replays);
        calendar = calendar == null ? TradingCalendar.DEFAULT : calendar;
        auctionCutoffs = auctionCutoffs == null ? AuctionCutoffs.NONE : auctionCutoffs;
        priceProtection = priceProtection == null ? PriceProtection.NONE : priceProtection;
        if (instruments.isEmpty()) throw new IllegalArgumentException("at least one instrument is required");
        Map<String, Instrument> seen = new LinkedHashMap<>();
        for (Instrument instrument : instruments) {
            if (seen.put(instrument.symbol(), instrument) != null) {
                throw new IllegalArgumentException("duplicate instrument " + instrument.symbol());
            }
        }
        if (circuitBreakerIndex != null && !seen.containsKey(circuitBreakerIndex)) {
            throw new IllegalArgumentException("circuit breaker index " + circuitBreakerIndex + " is not an instrument");
        }
        Map<String, String> flowIds = new LinkedHashMap<>();
        for (Flow flow : flows) {
            if (!seen.containsKey(flow.symbol())) throw new IllegalArgumentException("flow for unknown instrument " + flow.symbol());
            // Flow order ids are only unique within one flow, and a shared id would trade with itself.
            for (String id : List.of(flow.maker(), flow.taker())) {
                String other = flowIds.put(id, flow.symbol());
                if (other != null) {
                    throw new IllegalArgumentException("flow participant " + id + " is used twice (flows for " + other + " and "
                        + flow.symbol() + "); give each flow its own maker and taker");
                }
            }
        }
        for (Replay replay : replays) {
            if (!seen.containsKey(replay.symbol())) throw new IllegalArgumentException("replay for unknown instrument " + replay.symbol());
            for (String id : List.of(replay.maker(), replay.taker())) {
                String other = flowIds.put(id, replay.symbol());
                if (other != null) {
                    throw new IllegalArgumentException("replay participant " + id + " is also used by the flow or replay for " + other
                        + "; give each its own maker and taker");
                }
            }
        }
        for (Map.Entry<java.time.LocalDate, LocalTime> early : calendar.earlyCloses().entrySet()) {
            LocalTime close = early.getValue();
            LocalTime call = close.minus(java.time.Duration.between(schedule.closingCall(), schedule.close()));
            if (!close.isAfter(startTime)) {
                throw new IllegalArgumentException("early close on " + early.getKey() + " at " + close
                    + " must be after the start time " + startTime + ", or that day never trades");
            }
            if (!close.isBefore(schedule.close()) || !call.isAfter(schedule.open()) || call.isAfter(close)) {
                throw new IllegalArgumentException("early close on " + early.getKey() + " at " + close + " must be before the usual close "
                    + schedule.close() + " and leave the closing call (from " + call + ") after the open " + schedule.open());
            }
        }
        Map<String, Participant> people = new LinkedHashMap<>();
        for (Participant participant : participants) {
            if (people.put(participant.id(), participant) != null) {
                throw new IllegalArgumentException("duplicate participant " + participant.id());
            }
            for (String symbol : participant.risk().restrictedSymbols()) {
                if (!seen.containsKey(symbol)) {
                    throw new IllegalArgumentException("participant " + participant.id() + " restricts unknown instrument " + symbol);
                }
            }
        }
    }

    /** This configuration with the participant added, unless one with its id is already configured. */
    public VenueConfig withParticipant(Participant participant) {
        for (Participant existing : participants) if (existing.id().equals(participant.id())) return this;
        List<Participant> more = new ArrayList<>(participants);
        more.add(participant);
        return new VenueConfig(schedule, startTime, defaultStpMode, autoRegister, instruments, more, flows, calendar, circuitBreakerIndex, auctionCutoffs, priceProtection, replays);
    }

    public VenueConfig withStartTime(LocalTime time) {
        return new VenueConfig(schedule, time, defaultStpMode, autoRegister, instruments, participants, flows, calendar, circuitBreakerIndex, auctionCutoffs, priceProtection, replays);
    }

    public VenueConfig withCalendar(TradingCalendar value) {
        return new VenueConfig(schedule, startTime, defaultStpMode, autoRegister, instruments, participants, flows, value, circuitBreakerIndex, auctionCutoffs, priceProtection, replays);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Schedule schedule = Schedule.DEFAULT;
        private LocalTime startTime;
        private StpMode stpMode = StpMode.NONE;
        private boolean autoRegister = true;
        private final List<Instrument> instruments = new ArrayList<>();
        private final List<Participant> participants = new ArrayList<>();
        private final List<Flow> flows = new ArrayList<>();
        private final List<Replay> replays = new ArrayList<>();
        private TradingCalendar calendar = TradingCalendar.DEFAULT;
        private String circuitBreakerIndex;
        private AuctionCutoffs auctionCutoffs = AuctionCutoffs.NONE;
        private PriceProtection priceProtection = PriceProtection.NONE;

        public Builder schedule(Schedule value) { this.schedule = value; return this; }
        public Builder startTime(LocalTime value) { this.startTime = value; return this; }
        public Builder stpMode(StpMode value) { this.stpMode = value; return this; }
        public Builder autoRegister(boolean value) { this.autoRegister = value; return this; }
        public Builder instrument(Instrument value) { this.instruments.add(value); return this; }
        public Builder participant(Participant value) { this.participants.add(value); return this; }
        public Builder flow(Flow value) { this.flows.add(value); return this; }
        public Builder replay(Replay value) { this.replays.add(value); return this; }
        public Builder calendar(TradingCalendar value) { this.calendar = value; return this; }
        public Builder circuitBreakerIndex(String value) { this.circuitBreakerIndex = value; return this; }
        public Builder auctionCutoffs(AuctionCutoffs value) { this.auctionCutoffs = value; return this; }
        public Builder priceProtection(PriceProtection value) { this.priceProtection = value; return this; }

        public VenueConfig build() {
            return new VenueConfig(schedule, startTime, stpMode, autoRegister, instruments, participants, flows, calendar, circuitBreakerIndex, auctionCutoffs, priceProtection, replays);
        }
    }
}
