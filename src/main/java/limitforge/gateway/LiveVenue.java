package limitforge.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import limitforge.core.CancelReason;
import limitforge.core.Event;
import limitforge.core.Participant;
import limitforge.core.Venue;
import limitforge.core.VenueConfig;
import limitforge.scenario.Command;
import limitforge.scenario.ScenarioParser;
import limitforge.scenario.ScenarioRunner;
import limitforge.scenario.ScenarioSession;
import limitforge.scenario.ScenarioWriter;
import limitforge.scenario.Step;

/**
 * A venue served over FIX and HTTP. Every operation runs on one event-loop thread, in arrival
 * order, so a live session is as deterministic as its input. Every command is journaled with the
 * virtual time at which it was applied; the journal is a scenario file that replays the session.
 */
public final class LiveVenue implements AutoCloseable {
    private static final LocalTime LAST_TIME = LocalTime.of(23, 59, 59);

    private final ServerOptions options;
    private final ExecutorService loop;
    private final ScheduledExecutorService ticker;
    private final CountDownLatch closed = new CountDownLatch(1);
    private final List<Step> journal = new ArrayList<>();
    private final Map<String, Integer> amendments = new HashMap<>();
    /** Wall-clock instant that corresponds to the venue's start time; set once the gateways listen. */
    private volatile long wallStart = System.nanoTime();
    private final LocalTime virtualStart;
    private ScenarioSession session;
    private FixGateway fix;
    private HttpApi http;
    private Thread loopThread;

    private LiveVenue(ServerOptions options) {
        this.options = options;
        this.virtualStart = options.venue.startTime();
        this.loop = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "limitforge-loop");
            thread.setDaemon(true);
            loopThread = thread;
            return thread;
        });
        this.ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "limitforge-clock");
            thread.setDaemon(true);
            return thread;
        });
    }

    public static LiveVenue start(ServerOptions options) {
        // Drop copy sessions are participants of the venue's configuration, so they survive a reset
        // and are in the journal's configuration.
        for (String session : options.dropCopies.keySet()) options.venue = options.venue.withParticipant(Participant.of(session));
        // FIX dates start on a fixed date: the one asked for, or the first trading date from today.
        // The journal keeps it. A first date that is not a trading date is refused.
        limitforge.core.TradingCalendar calendar = options.venue.calendar();
        if (options.date != null) calendar = new limitforge.core.TradingCalendar(options.date, calendar.holidays(), calendar.earlyCloses());
        options.venue = options.venue.withCalendar(calendar.startingOn(java.time.LocalDate.now(java.time.ZoneOffset.UTC)));
        LiveVenue live = new LiveVenue(options);
        live.call(() -> {
            live.newSession();
            return null;
        });
        try {
            live.fix = FixGateway.start(live, options);
            live.http = HttpApi.start(live, options);
        } catch (RuntimeException e) {
            live.close();
            throw e;
        }
        if (options.realtime) {
            // Virtual time starts when clients can connect, not while the listeners are starting.
            live.call(() -> {
                live.wallStart = System.nanoTime();
                return null;
            });
            live.ticker.scheduleAtFixedRate(() -> live.call(() -> {
                live.syncClock();
                return null;
            }), 50, 50, TimeUnit.MILLISECONDS);
        }
        return live;
    }

    // ------------------------------------------------------------------ operations (thread-safe)

    /** Executes steps (scenario syntax) in order; stops at the first step that cannot run. */
    public StepsResult applySteps(JsonNode steps) {
        return call(() -> {
            List<Step> parsed = ScenarioParser.parseSteps(steps, session.venue().config(), amendments);
            long before = session.venue().lastSeq();
            List<ScenarioRunner.Failure> failures = new ArrayList<>();
            String error = null;
            for (Step step : parsed) {
                if (options.realtime && step.at() != null) {
                    error = "step " + step.number() + ": the clock is realtime; remove 'at'";
                    break;
                }
                if (options.realtime && step.command() instanceof Command.NextDay) {
                    error = "step " + step.number() + ": nextDay needs the manual clock";
                    break;
                }
                LocalTime started = session.venue().now();
                long startedSeq = session.venue().lastSeq();
                try {
                    syncClock();
                    if (step.command() instanceof Command.NextDay) {
                        // Subscribers see the day's close (and its market data timestamps) before the roll.
                        if (step.at() != null) session.venue().advanceTo(step.at());
                        session.venue().closeDay();
                        publishMarketData();
                    }
                    // The clock has already been through the step's time if it was a nextDay.
                    Step run = step.command() instanceof Command.NextDay ? new Step(step.number(), null, step.command()) : step;
                    failures.addAll(session.execute(run));
                    record(step);
                } catch (RuntimeException e) {
                    error = "step " + step.number() + ": " + e.getMessage();
                    // A step can move the clock before it fails (nextDay runs the close first): the
                    // journal keeps that, so the replay reaches the same state.
                    if (session.venue().lastSeq() != startedSeq || !session.venue().now().equals(started)) {
                        journal.add(new Step(journal.size() + 1, session.venue().now(), null));
                    }
                    break;
                } finally {
                    publishMarketData();
                }
            }
            return new StepsResult(failures, error, session.venue().eventsAfter(before));
        });
    }

    /** Applies a command that arrived over FIX. */
    void applyFromFix(Command command) {
        applyFromFix(command, null);
    }

    /**
     * Applies a command that arrived over FIX, then calls {@code after} on the event loop with the
     * events it produced (before market data is published).
     */
    void applyFromFix(Command command, java.util.function.BiConsumer<Venue, List<Event>> after) {
        applyFromFix(command, null, after);
    }

    /**
     * As {@link #applyFromFix(Command, java.util.function.BiConsumer)}, calling {@code before} on the
     * event loop with the venue as it is just before the command (clock already moved).
     */
    void applyFromFix(Command command, java.util.function.Consumer<Venue> before,
                      java.util.function.BiConsumer<Venue, List<Event>> after) {
        submit(() -> {
            syncClock();
            if (before != null) before.accept(session.venue());
            Step step = new Step(0, null, command);
            long lastSeq = session.venue().lastSeq();
            try {
                session.execute(step);
                record(step);
                if (after != null) after.accept(session.venue(), session.venue().eventsAfter(lastSeq));
            } finally {
                if (fix != null) fix.commandDone();
                publishMarketData();
            }
            return null;
        });
    }

    /** Registers a FIX participant; returns false if the venue does not accept unknown participants. */
    boolean admit(String participant) {
        return call(() -> {
            Venue venue = session.venue();
            if (venue.participantIds().contains(participant)) return true;
            if (!venue.config().autoRegister()) return false;
            venue.register(Participant.of(participant));
            return true;
        });
    }

    void disconnected(String participant) {
        submit(() -> {
            if (fix != null) fix.marketDataDisconnected(participant);
            return null;
        });
        if (options.cancelOnDisconnect) {
            applyFromFix(new Command.CancelAll(participant, CancelReason.CANCEL_ON_DISCONNECT));
        } else if (query(venue -> venue.hasWorkingQuotes(participant))) {
            // Quotes always go with their session (T7, and Cboe requires it on quoting ports).
            applyFromFix(new Command.CancelQuotes(participant, List.of(), CancelReason.CANCEL_ON_DISCONNECT));
        }
    }

    public <T> T query(Function<Venue, T> reader) {
        return call(() -> {
            syncClock();
            return reader.apply(session.venue());
        });
    }

    /** Discards all orders and the journal; FIX sessions stay connected. */
    public void reset() {
        call(() -> {
            newSession();
            if (fix != null) fix.marketDataReset(session.venue());
            return null;
        });
    }

    /** The session so far as a scenario file. */
    public String journal() {
        return call(() -> {
            syncClock();
            List<Step> steps = new ArrayList<>(journal);
            LocalTime now = session.venue().now();
            LocalTime lastAt = null;
            for (Step step : steps) {
                if (step.command() instanceof Command.NextDay) lastAt = null; // times start again on a new day
                if (step.at() != null) lastAt = step.at();
            }
            if (lastAt == null || now.isAfter(lastAt)) steps.add(new Step(steps.size() + 1, now, null));
            return ScenarioWriter.write("Recorded session " + LocalDateTime.now().withNano(0),
                "Commands received by a live LimitForge venue, with the virtual time each was applied. "
                    + "Add expect steps and run it with 'limitforge test'.",
                session.venue().config(), steps);
        });
    }

    public LocalTime now() {
        return query(Venue::now);
    }

    public List<String> symbols() {
        return query(Venue::symbols);
    }

    public int fixPort() {
        return fix.port();
    }

    public int httpPort() {
        return http.port();
    }

    public boolean realtime() {
        return options.realtime;
    }

    FixGateway fix() {
        return fix;
    }

    public void awaitShutdown() {
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        ticker.shutdownNow();
        if (http != null) http.stop();
        if (fix != null) fix.stop();
        loop.shutdownNow();
        closed.countDown();
    }

    // ------------------------------------------------------------------ loop-confined helpers

    private void newSession() {
        VenueConfig config = options.venue;
        if (options.realtime) {
            config = config.withStartTime(currentVirtualTime());
        }
        session = new ScenarioSession(config);
        journal.clear();
        amendments.clear();
        session.venue().addListener(this::publish);
        session.venue().addSessionListener(() -> {
            if (fix != null) fix.sessionChanged(session.venue());
        });
    }

    private void publish(Event event) {
        if (fix != null) fix.onEvent(event, session.venue());
    }

    private void record(Step step) {
        if (step.command() instanceof Command.Expect) return;
        // nextDay moves the clock itself (to the next day's start), so it keeps only the time given
        // with it, if any, which is when today's part of it ran.
        LocalTime at = step.command() instanceof Command.NextDay ? step.at() : session.venue().now();
        journal.add(new Step(journal.size() + 1, at, step.command()));
    }

    private void syncClock() {
        if (!options.realtime) return;
        LocalTime target = currentVirtualTime();
        if (target.isAfter(session.venue().now())) {
            session.venue().advanceTo(target);
            publishMarketData();
        }
    }

    private void publishMarketData() {
        if (fix != null) fix.flushMarketData(session.venue());
    }

    private LocalTime currentVirtualTime() {
        double elapsedSeconds = (System.nanoTime() - wallStart) / 1e9 * options.speed;
        long nanos = virtualStart.toNanoOfDay() + (long) (elapsedSeconds * 1e9);
        nanos = (nanos / 1_000_000) * 1_000_000; // millisecond resolution keeps journals readable
        return nanos >= LAST_TIME.toNanoOfDay() ? LAST_TIME : LocalTime.ofNanoOfDay(nanos);
    }

    private <T> T call(Callable<T> task) {
        if (Thread.currentThread() == loopThread) {
            try {
                return task.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        Future<T> future = submit(task);
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException(e.getCause());
        }
    }

    private <T> Future<T> submit(Callable<T> task) {
        try {
            return loop.submit(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            throw new IllegalStateException("the venue is shutting down", e);
        }
    }

    /** Outcome of posted steps: expectation failures, an execution error, and the events they produced. */
    public record StepsResult(List<ScenarioRunner.Failure> failures, String error, List<Event> events) {
        public boolean ok() {
            return failures.isEmpty() && error == null;
        }
    }
}
