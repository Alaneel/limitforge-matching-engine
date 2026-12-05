package limitforge.core;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * A single-threaded, deterministic exchange. Time only moves when {@link #advanceTo} is called, so
 * the same sequence of calls always produces the same sequence of {@link Event}s.
 *
 * <p>Not thread-safe: callers that share a venue between threads must serialise access (the
 * live server does this with a single event-loop thread).
 */
public final class Venue {
    private final VenueConfig config;
    private final Map<String, InstrumentState> states = new LinkedHashMap<>();
    private final Map<String, Participant> participants = new LinkedHashMap<>();
    private final Map<String, Map<String, Order>> ordersByClOrdId = new HashMap<>();
    /**
     * ClOrdIDs of orders finished on an earlier day: free for reuse (FIX requires uniqueness within
     * a trading day), but still found when nothing today has the same id.
     */
    private final Map<String, Map<String, Order>> earlierClOrdIds = new HashMap<>();
    private final Map<Long, Order> ordersById = new LinkedHashMap<>();
    private final Map<String, TreeMap<String, Long>> positions = new TreeMap<>();
    private final Map<String, Map<String, Long>> reservedSells = new HashMap<>();
    private final Map<String, InjectedRejects> injectedRejects = new HashMap<>();
    /** Participants whose order entry is blocked, and why (CREDIT_LIMIT or KILL_SWITCH). */
    private final Map<String, String> blocked = new TreeMap<>();
    /** Today's executed notional per participant, buys and sells alike: for credit limits. */
    private final Map<String, BigDecimal> executedToday = new HashMap<>();
    /** Each participant's open order notional, kept as orders change: for credit limits. */
    private final Map<String, BigDecimal> openExposure = new HashMap<>();
    /** What each order counts for in {@link #openExposure} (orders counting nothing are left out). */
    private final Map<Long, BigDecimal> countedNotional = new HashMap<>();
    /** Orders that may have changed since {@link #openExposure} was last brought up to date. */
    private final Set<Long> exposureDirty = new HashSet<>();
    /** The participant's last order on each side, and how many duplicates of it in a row: for the duplicate check. */
    private final Map<String, DuplicateRun> duplicateRuns = new HashMap<>();
    private boolean settlingRisk;
    /** Per participant, the virtual times (nanos of day) of the messages counted in the last second. */
    private final Map<String, ArrayDeque<Long>> messageTimes = new HashMap<>();
    private final List<Event> events = new ArrayList<>();
    private final List<Consumer<Event>> listeners = new ArrayList<>();
    private final List<Runnable> sessionListeners = new ArrayList<>();
    private final List<FlowState> flows = new ArrayList<>();
    private final List<ReplayState> replays = new ArrayList<>();
    /**
     * Working GTD orders with an expire time, by expire day, time, then order id (entries of finished
     * orders are skipped lazily). Orders that expire at the end of a day are not here.
     */
    private final java.util.TreeSet<Order> expiries = new java.util.TreeSet<>(
        java.util.Comparator.comparingInt((Order o) -> o.expireDay).thenComparing(o -> o.expireAt)
            .thenComparingLong(o -> o.orderId));
    /**
     * Largest accepted order quantity. Book and auction totals are sums of quantities in a long;
     * this cap keeps millions of maximum-size orders far from overflow.
     */
    public static final long MAX_QUANTITY = 1_000_000_000_000L;
    private LocalTime now;
    private Phase schedulePhase;
    private long nextSeq = 1;
    private long nextOrderId = 1;
    private long nextTradeId = 1;
    private long nextPriority = 1;
    /** Added to a midpoint peg's priority sequence, so it ranks behind displayed orders at its price. */
    private static final long HIDDEN_PRIORITY = 1L << 62;
    private int day = 1;
    /** First trade id of the current day: earlier trades can no longer be busted. */
    private long firstTradeToday = 1;
    /** Every trade of the session by trade id, so it can be busted later. */
    private final TreeMap<Long, TradeRecord> trades = new TreeMap<>();
    /** Market-wide circuit breaker: the level of the halt in effect, 0 if none. */
    private int marketHalt;
    /** The highest circuit breaker level reached today (each level halts at most once a day). */
    private int marketLevelReached;
    /** When a Level 1 or 2 halt ends; null if none is running (or a Level 3 halt lasts the day). */
    private LocalTime marketHaltEnds;
    /** The circuit breaker index instrument's lowest price today in regular trading hours. */
    private BigDecimal indexLow;
    /** Declines from the previous close, in percent, for circuit breaker Levels 1, 2 and 3 (NYSE Rule 7.12). */
    private static final int[] MARKET_DECLINES = {7, 13, 20};
    private static final Duration MARKET_HALT = Duration.ofMinutes(15);
    /** Level 1 and 2 halt only up to this long before the end of regular trading hours (3:25 p.m. for 4:00 p.m.). */
    private static final Duration MARKET_HALT_CUTOFF = Duration.ofMinutes(35);

    public Venue(VenueConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.now = config.startTime();
        this.schedulePhase = schedule().phaseAt(now);
        for (Participant participant : config.participants()) register(participant);
        for (Instrument instrument : config.instruments()) {
            InstrumentState state = new InstrumentState(instrument, schedulePhase);
            states.put(instrument.symbol(), state);
        }
        for (InstrumentState state : states.values()) {
            emit(new Event.PhaseChanged(seq(), now, state.instrument.symbol(), state.phase));
            if (state.phase == Phase.CONTINUOUS) startBands(state);
        }
        for (Flow flow : config.flows()) {
            Instrument instrument = states.get(flow.symbol()).instrument;
            BigDecimal mid = flow.mid() != null ? flow.mid() : instrument.referencePrice();
            if (mid == null) {
                throw new IllegalArgumentException("flow " + flow.symbol() + " needs a mid price or an instrument reference price");
            }
            if (!instrument.isOnTick(mid)) throw new IllegalArgumentException("flow " + flow.symbol() + ": mid is not on tick");
            register(Participant.of(flow.maker()));
            register(Participant.of(flow.taker()));
            flows.add(new FlowState(flow, instrument.normalise(mid), firstTick(flow)));
        }
        for (Replay replay : config.replays()) {
            register(Participant.of(replay.maker()));
            register(Participant.of(replay.taker()));
            replays.add(new ReplayState(replay));
        }
    }

    // ------------------------------------------------------------------ commands

    /** Registers a participant at run time (for example on FIX logon). Existing participants are kept. */
    public void register(Participant participant) {
        if (participants.containsKey(participant.id())) return;
        participants.put(participant.id(), participant);
        TreeMap<String, Long> held = positions.computeIfAbsent(participant.id(), id -> new TreeMap<>());
        held.putAll(participant.positions());
    }

    public void addListener(Consumer<Event> listener) {
        listeners.add(listener);
    }

    /**
     * Called each time the venue-wide session ({@link #sessionPhase()}) or the trading day changes,
     * after the change's own events: the opening auction, the closing call, the closing auction or
     * the new day's phases. Called even if no instrument changes phase (all halted). Not called
     * when the venue is created.
     */
    public void addSessionListener(Runnable listener) {
        sessionListeners.add(listener);
    }

    private void sessionChanged() {
        for (Runnable listener : sessionListeners) listener.run();
    }

    /** Today's schedule: the venue's, or an earlier close on an early close day. */
    public Schedule schedule() {
        return config.calendar().scheduleOf(day, config.schedule());
    }

    /** Moves virtual time forward, running every scheduled phase change and auction on the way. */
    public void advanceTo(LocalTime time) {
        try {
            advanceToNow(time);
        } finally {
            settleRisk();
        }
    }

    private void advanceToNow(LocalTime time) {
        Objects.requireNonNull(time, "time");
        if (time.isBefore(now)) {
            throw new IllegalArgumentException("time cannot go backwards: now " + now + ", requested " + time);
        }
        Schedule schedule = schedule();
        while (true) {
            LocalTime scheduled = switch (schedulePhase) {
                case OPENING_CALL, PRE_MARKET -> schedule.open();
                case CONTINUOUS -> schedule.closingCall();
                case CLOSING_CALL -> schedule.close();
                case POST_MARKET -> schedule.postMarket();
                // Closed before the pre-market session starts, or for the rest of the day.
                case CLOSED -> schedule.preMarket() != null && now.isBefore(schedule.preMarket()) ? schedule.preMarket() : null;
                default -> null;
            };
            boolean scheduleDue = scheduled != null && !scheduled.isAfter(time);
            FlowState flow = null;
            for (FlowState candidate : flows) {
                if (candidate.next != null && (flow == null || candidate.next.isBefore(flow.next))) flow = candidate;
            }
            boolean flowDue = flow != null && !flow.next.isAfter(time);
            ReplayState replay = null;
            for (ReplayState candidate : replays) {
                LocalTime next = candidate.next(day);
                if (next != null && (replay == null || next.isBefore(replay.next(day)))) replay = candidate;
            }
            boolean replayDue = replay != null && !replay.next(day).isAfter(time);
            InstrumentState ending = null;
            for (InstrumentState candidate : states.values()) {
                if (candidate.interruptionEnds != null
                    && (ending == null || candidate.interruptionEnds.isBefore(ending.interruptionEnds))) {
                    ending = candidate;
                }
            }
            boolean interruptionDue = ending != null && !ending.interruptionEnds.isAfter(time);
            InstrumentState banded = null;
            LocalTime bandCheck = null;
            for (InstrumentState candidate : states.values()) {
                LocalTime due = luldDue(candidate);
                if (due != null && (bandCheck == null || due.isBefore(bandCheck))) {
                    banded = candidate;
                    bandCheck = due;
                }
            }
            boolean bandDue = bandCheck != null && !bandCheck.isAfter(time);
            while (!expiries.isEmpty() && !expiries.first().isWorking()) expiries.pollFirst();
            Order expiring = expiries.isEmpty() ? null : expiries.first();
            boolean expiryDue = expiring != null && expiring.expireDay == day && !expiring.expireAt.isAfter(time);
            LocalTime marketResume = marketHaltEnds;
            boolean marketResumeDue = marketResume != null && !marketResume.isAfter(time);
            // At one instant: expiries, then the schedule, then the end of a market-wide halt, then the
            // end of a volatility interruption, then Limit Up-Limit Down checks, then flow, then replays.
            Due due = null;
            if (expiryDue) due = Due.earlier(due, expiring.expireAt, 0);
            if (scheduleDue) due = Due.earlier(due, scheduled, 1);
            if (marketResumeDue) due = Due.earlier(due, marketResume, 2);
            if (interruptionDue) due = Due.earlier(due, ending.interruptionEnds, 3);
            if (bandDue) due = Due.earlier(due, bandCheck, 4);
            if (flowDue) due = Due.earlier(due, flow.next, 5);
            if (replayDue) due = Due.earlier(due, replay.next(day), 6);
            if (due == null) break;
            if (due.rank() == 0) {
                // An order is no longer valid at its expire time, so it expires before anything else at that instant.
                expiries.pollFirst();
                if (expiring.expireAt.isAfter(now)) now = expiring.expireAt; // never back in time
                terminate(expiring, CancelReason.EXPIRED, null);
                publishMarketData(states.get(expiring.symbol));
            } else if (due.rank() == 1) {
                // A phase change at the same instant as a flow tick happens first.
                now = scheduled;
                if (schedulePhase == Phase.CLOSED) {
                    schedulePhase = Phase.PRE_MARKET;
                    startPreMarket();
                } else if (schedulePhase == Phase.OPENING_CALL || schedulePhase == Phase.PRE_MARKET) {
                    schedulePhase = Phase.CONTINUOUS;
                    openMarket();
                } else if (schedulePhase == Phase.CONTINUOUS) {
                    schedulePhase = Phase.CLOSING_CALL;
                    startClosingCall();
                } else if (schedulePhase == Phase.CLOSING_CALL) {
                    // After a Level 3 halt the market stays closed: no post-market session.
                    schedulePhase = schedule.postMarket() != null && marketHalt != 3 ? Phase.POST_MARKET : Phase.CLOSED;
                    closeMarket();
                } else {
                    schedulePhase = Phase.CLOSED;
                    endPostMarket();
                }
                sessionChanged();
            } else if (due.rank() == 2) {
                now = marketResume;
                endMarketHalt();
            } else if (due.rank() == 3) {
                now = ending.interruptionEnds;
                endInterruption(ending);
            } else if (due.rank() == 4) {
                now = bandCheck;
                luldCheck(banded);
            } else if (due.rank() == 6) {
                // A message due before now (the file starts before the venue's start time, or a live
                // venue's clock is past it) is played at once: virtual time never goes back.
                LocalTime recorded = replay.next(day);
                if (recorded.isAfter(now)) now = recorded;
                play(replay);
            } else {
                now = flow.next;
                tick(flow);
                LocalTime next = flow.next.plus(flow.spec.every());
                // Stop after the close, and at midnight rather than wrapping around.
                flow.next = dayOver() || !next.isAfter(flow.next) ? null : next;
            }
            settleRisk(); // a breach is caught at the event that causes it, not at the end of a long advance
        }
        now = time;
    }

    /** Closed for the rest of the day (not closed before a pre-market session starts). */
    private boolean dayOver() {
        LocalTime preMarket = schedule().preMarket();
        return schedulePhase == Phase.CLOSED && (preMarket == null || !now.isBefore(preMarket));
    }

    /** The next thing due in {@link #advanceTo}: the earliest time, and at one time the lowest rank. */
    private record Due(LocalTime time, int rank) {
        static Due earlier(Due due, LocalTime time, int rank) {
            return due == null || time.isBefore(due.time) || time.equals(due.time) && rank < due.rank ? new Due(time, rank) : due;
        }
    }

    /** Enters an order. Returns the accepted order, or null if it was rejected (see the events). */
    public OrderView submit(NewOrder request) {
        try {
            return submitNow(request);
        } finally {
            settleRisk();
        }
    }

    private OrderView submitNow(NewOrder request) {
        Objects.requireNonNull(request, "request");
        String who = request.participant();
        Participant participant = who == null ? null : participants.get(who);
        if (participant == null && who != null && !who.isBlank() && config.autoRegister()) {
            register(Participant.of(who));
            participant = participants.get(who);
        }
        if (participant == null) {
            return reject(request, RejectCode.UNKNOWN_PARTICIPANT, "Unknown participant " + who);
        }
        if (throttled(participant)) {
            return reject(request, RejectCode.THROTTLED, throttleText(participant));
        }
        if (request.clOrdId() == null || request.clOrdId().isBlank()) {
            return reject(request, RejectCode.MISSING_CLORDID, "A client order id is required");
        }
        if (isUsed(who, request.clOrdId())) {
            return reject(request, RejectCode.DUPLICATE_CLORDID, "Client order id " + request.clOrdId() + " was already used");
        }
        InstrumentState state = request.symbol() == null ? null : states.get(request.symbol());
        if (state == null) {
            return reject(request, RejectCode.UNKNOWN_SYMBOL, "Unknown symbol " + request.symbol());
        }
        if (request.side() == null) {
            return reject(request, RejectCode.INVALID_SIDE, "Side is required");
        }
        if (request.shortSale() != null && request.side() != Side.SELL) {
            return reject(request, RejectCode.INVALID_SIDE, "Only sells can be marked short");
        }
        String block = blockedText(who);
        if (block != null) return reject(request, RejectCode.BLOCKED, block);
        if (participant.risk().restrictedSymbols().contains(request.symbol())) {
            return reject(request, RejectCode.RESTRICTED_SYMBOL, request.symbol() + " is on " + who + "'s restricted list");
        }
        InjectedRejects injected = injectedRejects.get(who);
        if (injected != null && injected.remaining > 0) {
            injected.remaining--;
            if (injected.remaining == 0) injectedRejects.remove(who);
            return reject(request, RejectCode.INJECTED, injected.text);
        }
        Instrument instrument = state.instrument;
        if (request.quantity() <= 0 || request.quantity() % instrument.lotSize() != 0
            || request.quantity() > MAX_QUANTITY) {
            return reject(request, RejectCode.INVALID_QUANTITY, "Quantity must be a positive multiple of the lot size "
                + instrument.lotSize() + ", at most " + MAX_QUANTITY);
        }
        BigDecimal price = null;
        if (request.orderType().hasLimit()) {
            RejectCode problem = checkPrice(state, request.price());
            if (problem != null) return reject(request, problem, priceProblem(problem, state, request.price()));
            price = instrument.normalise(request.price());
        } else if (request.orderType() == OrderType.MIDPOINT_PEG) {
            if (request.price() != null) { // an optional limit price
                RejectCode problem = checkPrice(state, request.price());
                if (problem != null) return reject(request, problem, priceProblem(problem, state, request.price()));
                price = instrument.normalise(request.price());
            }
        } else if (request.price() != null) {
            return reject(request, RejectCode.INVALID_PRICE, "Market and stop market orders must not have a price");
        }
        BigDecimal stopPrice = null;
        if (request.orderType().isStop()) {
            String problem = stopProblem(state, request.stopPrice());
            if (problem != null) return reject(request, RejectCode.INVALID_STOP_PRICE, problem);
            TimeInForce tif = request.timeInForce();
            if (tif != TimeInForce.DAY && tif != TimeInForce.GTC && tif != TimeInForce.GTD) {
                // T7 Xetra 5.2.1: execution conditions and trading restrictions are not supported for stop orders.
                return reject(request, RejectCode.INVALID_TIME_IN_FORCE, "Stop orders may only be DAY, GTC or GTD");
            }
            stopPrice = instrument.normalise(request.stopPrice());
        } else if (request.stopPrice() != null) {
            return reject(request, RejectCode.INVALID_STOP_PRICE, "Only stop and stop limit orders take a stop price");
        }
        if (instrument.currency() != null && !participant.currencies().isEmpty()
            && !participant.currencies().contains(instrument.currency())) {
            return reject(request, RejectCode.CURRENCY_NOT_PERMITTED,
                who + " may not trade " + instrument.currency());
        }
        if (participant.maxOrderQty() > 0 && request.quantity() > participant.maxOrderQty()) {
            return reject(request, RejectCode.EXCEEDS_MAX_QUANTITY,
                "Quantity exceeds the limit of " + participant.maxOrderQty());
        }
        RiskLimits risk = participant.risk();
        String notional = notionalProblem(state, risk, request.quantity(), price);
        if (notional != null) return reject(request, RejectCode.EXCEEDS_MAX_NOTIONAL, notional);
        String duplicate = duplicateProblem(who, risk, request, price, stopPrice);
        if (duplicate != null) return reject(request, RejectCode.DUPLICATE_ORDER, duplicate);
        TimeInForce entryTif = request.timeInForce();
        boolean tradesNow = state.phase.isContinuous() && (!state.phase.isExtended() || request.extendedHours())
            && entryTif != TimeInForce.AT_THE_CLOSE && entryTif != TimeInForce.AT_THE_OPEN && !request.postOnly()
            && !request.orderType().isStop();
        BigDecimal creditPrice = creditPrice(state, request.side(), request.orderType(), request.shortSale(), tradesNow, price);
        String credit = creditProblem(who, risk, BigDecimal.ZERO,
            creditPrice == null ? BigDecimal.ZERO : creditPrice.multiply(BigDecimal.valueOf(request.quantity())));
        if (credit != null) return reject(request, RejectCode.CREDIT_LIMIT, credit);
        if (request.displayQty() != 0) {
            String problem = request.displayQty() < 0 || request.displayQty() % instrument.lotSize() != 0
                ? "Display quantity must be a positive multiple of the lot size " + instrument.lotSize()
                : request.displayQty() >= request.quantity() ? "Display quantity must be less than the order quantity"
                : request.orderType() != OrderType.LIMIT ? "Only limit orders can be icebergs"
                : request.timeInForce() == TimeInForce.IOC || request.timeInForce() == TimeInForce.FOK
                    ? "Immediate-or-cancel and fill-or-kill orders cannot be icebergs" : null;
            if (problem != null) return reject(request, RejectCode.INVALID_DISPLAY_QTY, problem);
        }
        // A midpoint peg is never displayed anyway: hidden says nothing more about it.
        if (request.hidden() && request.orderType() != OrderType.MIDPOINT_PEG) {
            String problem = request.orderType() != OrderType.LIMIT ? "Only limit orders can be hidden"
                : request.displayQty() != 0 ? "A hidden order displays nothing: it takes no display quantity"
                : switch (request.timeInForce()) {
                    case DAY, GTC, GTD -> null;
                    default -> "Hidden orders may only be DAY, GTC or GTD";
                };
            if (problem != null) return reject(request, RejectCode.INVALID_DISPLAY_QTY, problem);
        }
        if (request.minQty() != 0) {
            String problem = request.minQty() < 0 || request.minQty() % instrument.lotSize() != 0
                ? "Minimum quantity must be a positive multiple of the lot size " + instrument.lotSize()
                : request.minQty() > request.quantity() ? "Minimum quantity must not exceed the order quantity"
                // Fill-or-kill with MinQty equal to the quantity says the same thing twice: accepted.
                : request.timeInForce() == TimeInForce.FOK && request.minQty() == request.quantity() ? null
                : request.timeInForce() != TimeInForce.IOC ? "Only immediate-or-cancel orders take a minimum quantity" : null;
            if (problem != null) return reject(request, RejectCode.INVALID_MIN_QTY, problem);
        }
        if (request.postOnly()) {
            String problem = request.orderType() != OrderType.LIMIT ? "Only limit orders can be post-only"
                : switch (request.timeInForce()) {
                    case DAY, GTC, GTD -> null;
                    default -> "Post-only orders may only be DAY, GTC or GTD";
                };
            if (problem != null) return reject(request, RejectCode.INVALID_POST_ONLY, problem);
        }
        int expireDay = 0;
        if (request.timeInForce() == TimeInForce.GTD) {
            if (request.expireTime() == null && request.expireDay() == null) {
                return reject(request, RejectCode.INVALID_EXPIRE_TIME, "Good-till-date orders need an expire time or date");
            }
            expireDay = request.expireDay() == null ? day : request.expireDay();
            if (expireDay < day) {
                return reject(request, RejectCode.INVALID_EXPIRE_TIME, "Expire day " + expireDay + " is before today, day " + day);
            }
            if (expireDay == day && request.expireTime() != null && !request.expireTime().isAfter(now)) {
                return reject(request, RejectCode.INVALID_EXPIRE_TIME, "Expire time " + request.expireTime()
                    + " is not after the current time " + now);
            }
        } else if (request.expireTime() != null || request.expireDay() != null) {
            return reject(request, RejectCode.INVALID_EXPIRE_TIME, "Only good-till-date orders take an expire time or date");
        }
        if (request.orderType() == OrderType.MIDPOINT_PEG) {
            switch (request.timeInForce()) {
                case DAY, IOC, FOK -> {
                }
                default -> {
                    return reject(request, RejectCode.INVALID_TIME_IN_FORCE, "Midpoint peg orders may only be DAY, IOC or FOK");
                }
            }
        }
        if (request.extendedHours()) {
            String problem = request.orderType() != OrderType.LIMIT ? "Only limit orders can trade in extended hours"
                : request.timeInForce() == TimeInForce.AT_THE_OPEN || request.timeInForce() == TimeInForce.AT_THE_CLOSE
                ? "At-the-open and at-the-close orders trade only in their auction, not in extended hours" : null;
            if (problem != null) return reject(request, RejectCode.INVALID_TIME_IN_FORCE, problem);
        }
        String tifProblem = tifProblem(state, request, expireDay);
        if (tifProblem != null) {
            RejectCode code = state.phase == Phase.CLOSED ? RejectCode.MARKET_CLOSED : RejectCode.TIF_NOT_ALLOWED_IN_PHASE;
            return reject(request, code, tifProblem);
        }
        String late = entryCutoff(request);
        if (late != null) return reject(request, RejectCode.TOO_LATE, late);
        if (request.orderType() == OrderType.LIMIT) {
            String protection = limitProtection(state, request.side(), request.timeInForce(), price);
            if (protection != null) return reject(request, RejectCode.PRICE_PROTECTION, protection);
        }
        if (request.postOnly()) {
            BigDecimal contra = state.book.bestPrice(request.side().opposite());
            if (contra != null && crosses(request.side(), price, contra)) {
                return reject(request, RejectCode.WOULD_TAKE_LIQUIDITY, "Post-only order at " + price.toPlainString()
                    + " would trade against " + contraText(state, request.side(), contra));
            }
        }
        if (request.shortSale() == ShortSale.SHORT && request.orderType() == OrderType.MIDPOINT_PEG && restricted(state)) {
            return reject(request, RejectCode.SHORT_SALE_PRICE_TEST,
                "Midpoint peg orders marked short are not accepted while the short sale price test applies");
        }
        if (request.shortSale() == ShortSale.SHORT && request.orderType() == OrderType.MARKET && restricted(state)) {
            return reject(request, RejectCode.SHORT_SALE_PRICE_TEST,
                "Market orders marked short are not accepted while the short sale price test applies; send a limit order");
        }
        if (request.side() == Side.SELL && request.shortSale() == null && participant.positionCheck()) {
            long available = available(who, request.symbol());
            if (request.quantity() > available) {
                return reject(request, RejectCode.INSUFFICIENT_POSITION,
                    "Sell quantity " + request.quantity() + " exceeds available position " + available);
            }
        }

        withdrawQuoteContra();
        StpMode stp = request.stpMode() != null ? request.stpMode()
            : participant.stpMode() != null ? participant.stpMode() : config.defaultStpMode();
        Order order = new Order(nextOrderId++, who, request.clOrdId(), request.symbol(), request.side(),
            request.orderType(), request.timeInForce(), request.orderType() == OrderType.MIDPOINT_PEG ? null : price,
            request.quantity(), participant.stpGroup(), stp,
            now, nextPriority++, request.displayQty(), expireDay, request.expireTime(), stopPrice);
        if (order.isPeg()) {
            order.pegLimit = price;
            order.price = pegPrice(state, order.side, price); // the acknowledgement shows where it is pegged
            order.prioritySeq = hiddenPriority();
        }
        if (request.hidden() && !order.isPeg()) {
            order.hidden = true;
            order.prioritySeq = hiddenPriority();
        }
        order.minQty = request.minQty();
        order.postOnly = request.postOnly();
        order.shortSale = request.shortSale();
        order.extendedHours = request.extendedHours();
        ordersById.put(order.orderId, order);
        ordersByClOrdId.computeIfAbsent(who, id -> new HashMap<>()).put(order.clOrdId, order);
        noteQuoteSide(order); // before it can trade, so fills on arrival count as quote fills
        if (order.expireAt != null) expiries.add(order);
        if (reserves(order)) reserve(order, order.leavesQty);
        emit(new Event.OrderAccepted(seq(), now, order.orderId, who, order.clOrdId, order.symbol, order.side,
            order.type, order.tif, order.isPeg() ? order.pegLimit : order.price, order.quantity, order.stopPrice));

        if (order.waiting) {
            state.stops.put(order.orderId, order);
            return view(order);
        }
        if (order.tif == TimeInForce.AT_THE_CLOSE && (schedulePhase == Phase.OPENING_CALL
            || schedulePhase == Phase.CONTINUOUS || schedulePhase == Phase.PRE_MARKET)) {
            order.held = true;
            state.held.put(order.prioritySeq, order);
            return view(order);
        }
        if (state.phase.isExtended() && !order.extendedHours) {
            // A regular-hours order waits off the book until regular hours start.
            order.held = true;
            state.held.put(order.prioritySeq, order);
            publishMarketData(state);
            return view(order);
        }
        enter(state, order);
        triggerStops(state);
        return view(order);
    }

    /** An incoming order (new, or a stop just triggered) meets the book. */
    private void enter(InstrumentState state, Order order) {
        exposureDirty.add(order.orderId);
        if (order.isPeg()) {
            state.pegs.put(order.orderId, order);
            order.price = pegPrice(state, order.side, order.pegLimit);
            if (order.price == null) {
                // One side of the book is empty: it waits off the book until there is a midpoint again.
                if (order.tif == TimeInForce.IOC || order.tif == TimeInForce.FOK) terminate(order, CancelReason.NO_MIDPOINT, null);
                publishMarketData(state);
                return;
            }
        }
        if (order.shortSale == ShortSale.SHORT && restricted(state) && order.isMarket() && !order.isPeg()
            && order.tif != TimeInForce.IOC && order.tif != TimeInForce.FOK) {
            // A triggered stop: a market short sale has no price to re-price.
            terminate(order, CancelReason.SHORT_SALE_PRICE_TEST, null);
            return;
        }
        if (!order.isPeg() && !order.isMarket() && order.tif != TimeInForce.IOC && order.tif != TimeInForce.FOK) {
            // Priced through a Limit Up-Limit Down band, or a short sale at or below the bid under the price test.
            BigDecimal target = workingPrice(state, order, order.price, null);
            if (target.compareTo(order.price) != 0) {
                BigDecimal limit = order.price;
                order.price = target;
                order.ownLimit = limit;
                emit(new Event.OrderRepriced(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                    order.side, limit, target, limit));
            }
        }
        if (state.phase.isCall()) {
            state.book.add(order);
            publishMarketData(state);
            return;
        }
        // A market order (or a triggered stop) is collared from the market as it arrives.
        if (order.isMarket() && !order.isPeg()) order.collar = marketCollar(state, order.side);
        if (order.shortSale == ShortSale.SHORT && restricted(state)
            && (order.tif == TimeInForce.IOC || order.tif == TimeInForce.FOK)) {
            BigDecimal bid = quotePrice(state, Side.BUY);
            if (bid != null && order.price.compareTo(bid) <= 0) {
                // It may trade only above the best bid: with odd lots or hidden bids there, at a tick above
                // the bid (re-priced, as a resting one would be); with none, nothing may, and it is cancelled.
                BigDecimal floor = state.instrument.tickAbove(bid);
                BigDecimal best = state.book.bestPrice(Side.BUY);
                if (best == null || best.compareTo(floor) < 0) {
                    terminate(order, CancelReason.SHORT_SALE_PRICE_TEST, null);
                    return;
                }
                BigDecimal limit = order.price;
                order.price = floor;
                order.ownLimit = limit;
                emit(new Event.OrderRepriced(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                    order.side, limit, floor, limit));
            }
        }
        // Fill-or-kill must fill completely on arrival, an IOC with a minimum quantity at least that much.
        long needed = order.tif == TimeInForce.FOK ? order.leavesQty : order.minQty;
        if (needed > 0 && !fillable(state, order, false, false, false, needed)) {
            terminate(order, order.tif == TimeInForce.FOK ? CancelReason.FOK_UNFILLED : CancelReason.MIN_QTY_UNFILLED, null);
            return;
        }
        if (needed > 0 && !fillable(state, order, false, true, false, needed)) {
            terminate(order, CancelReason.PRICE_BAND, null);
            return;
        }
        if (needed > 0 && !fillable(state, order, true, true, false, needed)) {
            terminate(order, CancelReason.OUTSIDE_PRICE_RANGE, null);
            return;
        }
        if (needed > 0 && order.collar != null && !fillable(state, order, true, true, true, needed)) {
            terminate(order, CancelReason.MARKET_COLLAR, null);
            return;
        }
        Breach breach = matchAggressor(state, order);
        if (order.isWorking()) {
            if (breach == COLLAR_STOP) {
                terminate(order, CancelReason.MARKET_COLLAR, null);
            } else if (breach == BAND_STOP && (order.isMarket() || order.tif == TimeInForce.IOC || order.tif == TimeInForce.FOK)) {
                terminate(order, CancelReason.PRICE_BAND, null);
            } else if (breach == BAND_STOP) {
                order.showPeak(); // cannot happen: a resting order's price is inside the bands
                state.book.add(order);
            } else if (breach != null && (order.tif == TimeInForce.IOC || order.tif == TimeInForce.FOK)) {
                terminate(order, CancelReason.OUTSIDE_PRICE_RANGE, null);
            } else if (breach != null) {
                // The rest of the order waits in the book for the interruption's own price determination.
                order.showPeak();
                state.book.add(order);
                interrupt(state, AuctionType.VOLATILITY, breach);
            } else if (order.isMarket()) terminate(order, CancelReason.NO_LIQUIDITY, null);
            else if (order.tif == TimeInForce.IOC || order.tif == TimeInForce.FOK) {
                terminate(order, CancelReason.IOC_REMAINDER, null);
            } else {
                order.showPeak(); // a partly filled iceberg rests with a fresh peak
                state.book.add(order);
            }
        }
        publishMarketData(state);
    }

    // ------------------------------------------------------------------ stop orders

    private String stopProblem(InstrumentState state, BigDecimal stop) {
        if (stop == null || stop.signum() <= 0) return "Stop orders need a positive stop price";
        if (!state.instrument.isOnTick(stop)) {
            return "Stop price " + stop.toPlainString() + " is not a multiple of the tick size "
                + state.instrument.tickTextAt(stop);
        }
        return null;
    }

    /**
     * Triggers the stop orders whose stop price the instrument's trades since the last call have
     * reached: a buy stop when a trade was at or above its stop price, a sell stop at or below
     * (T7 Xetra 5.2.1). Triggered orders enter in order of entry, each with a new time priority,
     * and their own trades can trigger further stops. After the close nothing triggers.
     */
    private void triggerStops(InstrumentState state) {
        while (!state.tradePrices.isEmpty()) {
            List<BigDecimal> prices = new ArrayList<>(state.tradePrices);
            state.tradePrices.clear();
            // Nothing triggers after the close, or in extended hours (stops work in regular hours).
            if (state.phase == Phase.CLOSED || state.phase.isExtended() || state.stops.isEmpty()) return;
            BigDecimal high = Collections.max(prices);
            BigDecimal low = Collections.min(prices);
            List<Order> triggered = new ArrayList<>();
            for (Order stop : state.stops.values()) {
                if (stop.side == Side.BUY ? high.compareTo(stop.stopPrice) >= 0 : low.compareTo(stop.stopPrice) <= 0) {
                    triggered.add(stop);
                }
            }
            for (Order order : triggered) {
                // The order before it has finished matching: market maker protection it tripped pulls the quotes first.
                settleQuoteProtection();
                if (!order.waiting || !order.isWorking()) continue;
                state.stops.remove(order.orderId);
                order.waiting = false;
                order.prioritySeq = priority(order);
                emit(new Event.OrderTriggered(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                    order.side, order.stopPrice, firstReaching(prices, order)));
                enter(state, order);
            }
        }
    }

    /** The first of the trades that reached the stop's price. */
    private static BigDecimal firstReaching(List<BigDecimal> prices, Order stop) {
        for (BigDecimal price : prices) {
            if (stop.side == Side.BUY ? price.compareTo(stop.stopPrice) >= 0 : price.compareTo(stop.stopPrice) <= 0) {
                return price;
            }
        }
        throw new IllegalStateException("no trade reached stop " + stop.orderId);
    }

    /**
     * Cancels an order identified by any client order id it has had.
     *
     * @param requestClOrdId the cancel request's own id (FIX tag 11 on an OrderCancelRequest); may be null
     */
    public void cancel(String participant, String origClOrdId, String requestClOrdId) {
        try {
            cancelNow(participant, origClOrdId, requestClOrdId);
        } finally {
            settleRisk();
        }
    }

    private void cancelNow(String participant, String origClOrdId, String requestClOrdId) {
        Order order = find(participant, origClOrdId);
        Participant owner = participants.get(participant);
        if (owner != null && throttled(owner)) {
            emit(new Event.CancelRejected(seq(), now, participant, requestClOrdId, origClOrdId,
                order == null ? null : order.symbol, Event.RequestType.CANCEL, RejectCode.THROTTLED,
                order == null ? null : order.status, throttleText(owner)));
            return;
        }
        if (order == null) {
            emit(new Event.CancelRejected(seq(), now, participant, requestClOrdId, origClOrdId, null,
                Event.RequestType.CANCEL, RejectCode.UNKNOWN_ORDER, null, "Unknown order " + origClOrdId));
            return;
        }
        if (requestClOrdId != null && isUsed(participant, requestClOrdId)) {
            emit(new Event.CancelRejected(seq(), now, participant, requestClOrdId, origClOrdId, order.symbol,
                Event.RequestType.CANCEL, RejectCode.DUPLICATE_CLORDID, order.status,
                "Client order id " + requestClOrdId + " was already used"));
            return;
        }
        if (!order.isWorking()) {
            emit(new Event.CancelRejected(seq(), now, participant, requestClOrdId, origClOrdId, order.symbol,
                Event.RequestType.CANCEL, RejectCode.TOO_LATE, order.status, "Order is already " + order.status));
            return;
        }
        String locked = cancelCutoff(order);
        if (locked != null) {
            emit(new Event.CancelRejected(seq(), now, participant, requestClOrdId, origClOrdId, order.symbol,
                Event.RequestType.CANCEL, RejectCode.TOO_LATE, order.status, locked));
            return;
        }
        String previous = order.clOrdId;
        if (requestClOrdId != null) adoptClOrdId(order, requestClOrdId);
        terminate(order, CancelReason.REQUESTED, previous);
        publishMarketData(states.get(order.symbol));
    }

    /**
     * Amends price and/or total quantity (FIX OrderCancelReplaceRequest). A quantity decrease keeps
     * time priority; a price change or a quantity increase loses it. A new total quantity at or
     * below the filled quantity completes the order (FIX 4.4 order state matrix C.3.b/c).
     *
     * @param quantity new total quantity, or null to keep it
     * @param price    new limit price, or null to keep it
     */
    public void replace(String participant, String origClOrdId, String newClOrdId, Long quantity, BigDecimal price) {
        replace(participant, origClOrdId, newClOrdId, quantity, price, null);
    }

    /**
     * As {@link #replace(String, String, String, Long, BigDecimal)}, also changing a waiting stop
     * order's stop price ({@code stopPrice} null keeps it). Once triggered, a stop order amends like
     * the market or limit order it became.
     */
    public void replace(String participant, String origClOrdId, String newClOrdId, Long quantity, BigDecimal price,
                        BigDecimal stopPrice) {
        try {
            replaceNow(participant, origClOrdId, newClOrdId, quantity, price, stopPrice);
        } finally {
            settleRisk();
        }
    }

    private void replaceNow(String participant, String origClOrdId, String newClOrdId, Long quantity, BigDecimal price,
                        BigDecimal stopPrice) {
        Order order = find(participant, origClOrdId);
        Participant sender = participants.get(participant);
        if (sender != null && throttled(sender)) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.THROTTLED, throttleText(sender));
            return;
        }
        if (order == null) {
            replaceRejected(participant, newClOrdId, origClOrdId, null, RejectCode.UNKNOWN_ORDER, "Unknown order " + origClOrdId);
            return;
        }
        String block = blockedText(participant);
        if (block != null) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.BLOCKED, block);
            return;
        }
        if (newClOrdId == null || newClOrdId.isBlank()) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.MISSING_CLORDID, "A new client order id is required");
            return;
        }
        if (isUsed(participant, newClOrdId)) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.DUPLICATE_CLORDID,
                "Client order id " + newClOrdId + " was already used");
            return;
        }
        if (!order.isWorking()) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.TOO_LATE, "Order is already " + order.status);
            return;
        }
        String locked = cancelCutoff(order);
        if (locked != null) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.TOO_LATE, locked);
            return;
        }
        if (order.isMarket() && !order.waiting) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.NOT_REPLACEABLE, "Market orders cannot be amended");
            return;
        }
        InstrumentState state = states.get(order.symbol);
        if (state.phase == Phase.CLOSED) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.MARKET_CLOSED, "The market is closed");
            return;
        }
        long newQuantity = quantity == null ? order.quantity : quantity;
        // A quote's size is its new open quantity: limits apply to that, not to all it has traded today.
        long limitedQuantity = quoteReplace ? newQuantity - order.usedQty() : newQuantity;
        if (newQuantity <= 0 || newQuantity % state.instrument.lotSize() != 0 || limitedQuantity > MAX_QUANTITY) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.INVALID_QUANTITY,
                "Quantity must be a positive multiple of the lot size " + state.instrument.lotSize() + ", at most "
                    + MAX_QUANTITY);
            return;
        }
        if (price != null && !order.type.hasLimit() && !order.isPeg()) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.INVALID_PRICE,
                "Stop market orders have no limit price");
            return;
        }
        BigDecimal newStop = order.stopPrice;
        // An unchanged stop price is fine (FIX clients resend every field); only a change is checked.
        if (stopPrice != null && (order.stopPrice == null || stopPrice.compareTo(order.stopPrice) != 0)) {
            String problem = !order.type.isStop() ? "Only stop and stop limit orders take a stop price"
                : !order.waiting ? "The stop order has already been triggered" : stopProblem(state, stopPrice);
            if (problem != null) {
                replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.INVALID_STOP_PRICE, problem);
                return;
            }
            newStop = state.instrument.normalise(stopPrice);
        }
        // A midpoint peg's price is where it is pegged; what an amend changes is its limit.
        BigDecimal newPrice = order.isPeg() ? order.pegLimit : order.price;
        if (price != null) {
            RejectCode problem = checkPrice(state, price);
            if (problem != null) {
                replaceRejected(participant, newClOrdId, origClOrdId, order, problem, priceProblem(problem, state, price));
                return;
            }
            newPrice = state.instrument.normalise(price);
        }
        if (order.type == OrderType.LIMIT && price != null && newPrice.compareTo(order.ownLimit != null ? order.ownLimit : order.price) != 0) {
            String protection = limitProtection(state, order.side, order.tif, newPrice);
            if (protection != null) {
                replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.PRICE_PROTECTION, protection);
                return;
            }
        }
        // The price asked for decides, as for a new order: before any short sale re-pricing.
        if (order.postOnly && state.phase.isContinuous() && !order.held && newPrice.compareTo(order.price) != 0) {
            BigDecimal contra = state.book.bestPrice(order.side.opposite());
            if (contra != null && crosses(order.side, newPrice, contra)) {
                replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.WOULD_TAKE_LIQUIDITY,
                    "Post-only order at " + newPrice.toPlainString() + " would trade against "
                        + contraText(state, order.side, contra));
                return;
            }
        }
        // Restating the price the venue gave it (as FIX clients do) keeps a re-priced short sale's own limit.
        BigDecimal newOwnLimit = order.isPeg() ? null
            : price == null || newPrice.compareTo(order.price) == 0 ? order.ownLimit : null;
        if (price != null && !order.waiting && !order.isPeg()) {
            // Accepted where a new order would rest: at the band, or one tick above the best bid.
            BigDecimal target = workingPrice(state, order, newPrice, null);
            if (target.compareTo(newPrice) != 0) {
                newOwnLimit = newPrice;
                newPrice = target;
            }
        }
        Participant owner = participants.get(participant);
        if (owner.maxOrderQty() > 0 && limitedQuantity > owner.maxOrderQty()) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.EXCEEDS_MAX_QUANTITY,
                "Quantity exceeds the limit of " + owner.maxOrderQty());
            return;
        }
        long newLeaves = Math.max(0, newQuantity - order.usedQty());
        long extra = newLeaves - order.leavesQty;
        BigDecimal limitAfter = order.isPeg() ? newPrice : newOwnLimit != null ? newOwnLimit : newPrice;
        String notional = notionalProblem(state, owner.risk(), limitedQuantity, limitAfter);
        BigDecimal limitBefore = order.isPeg() ? order.pegLimit : order.ownLimit != null ? order.ownLimit : order.price;
        BigDecimal notionalBefore = orderNotional(state, quoteReplace ? order.leavesQty : order.quantity, limitBefore);
        BigDecimal notionalAfter = orderNotional(state, limitedQuantity, limitAfter);
        if (notional != null && notionalBefore != null && notionalAfter.compareTo(notionalBefore) <= 0) {
            notional = null; // an order already over the limit may still be made smaller (or left as it is)
        }
        if (notional != null) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.EXCEEDS_MAX_NOTIONAL, notional);
            return;
        }
        BigDecimal openBefore = openNotional(order);
        boolean replacedTradesNow = state.phase.isContinuous() && state.book.contains(order) && !order.postOnly;
        BigDecimal bookedAfter = creditPrice(state, order.side, order.type, order.shortSale, replacedTradesNow, newPrice);
        BigDecimal openAfter = bookedAfter == null ? BigDecimal.ZERO : bookedAfter.multiply(BigDecimal.valueOf(newLeaves));
        if (openAfter.compareTo(openBefore) > 0) {
            String credit = creditProblem(participant, owner.risk(), openBefore, openAfter);
            if (credit != null) {
                replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.CREDIT_LIMIT, credit);
                return;
            }
        }
        if (reserves(order) && extra > 0 && extra > available(participant, order.symbol)) {
            replaceRejected(participant, newClOrdId, origClOrdId, order, RejectCode.INSUFFICIENT_POSITION,
                "Increase of " + extra + " exceeds available position " + available(participant, order.symbol));
            return;
        }
        withdrawQuoteContra();
        noteQuoteSide(order);

        if (order.isPeg()) {
            amendPeg(state, order, newClOrdId, newQuantity, newLeaves, extra, newPrice);
            return;
        }
        if (order.waiting) {
            // Off the book: nothing to re-queue; the order gets its time priority when triggered.
            if (reserves(order)) reserve(order, extra);
            String previous = order.clOrdId;
            adoptClOrdId(order, newClOrdId);
            order.price = newPrice;
            order.stopPrice = newStop;
            if (newQuantity <= order.usedQty()) { // cannot happen before triggering, but keep the matrix rule
                endByAmend(order, newQuantity);
                state.stops.remove(order.orderId);
            } else {
                order.quantity = newQuantity;
                order.leavesQty = newLeaves;
            }
            emit(new Event.OrderReplaced(seq(), now, order.orderId, participant, order.clOrdId, previous, order.symbol,
                order.side, order.price, order.quantity, order.cumQty, order.leavesQty, true, order.status, order.stopPrice));
            return;
        }
        boolean priceChanged = newPrice.compareTo(order.price) != 0;
        boolean keepsPriority = !priceChanged && newQuantity <= order.quantity;
        boolean inBook = state.book.contains(order);
        if (inBook) state.book.remove(order);
        if (order.held) state.held.remove(order.prioritySeq);
        if (reserves(order)) reserve(order, extra);
        String previous = order.clOrdId;
        adoptClOrdId(order, newClOrdId);
        order.price = newPrice;
        order.ownLimit = newOwnLimit;
        if (newQuantity <= order.usedQty()) {
            order.held = false; // done: off the held list above, and no longer waiting for anything
            endByAmend(order, newQuantity);
            emit(new Event.OrderReplaced(seq(), now, order.orderId, participant, order.clOrdId, previous, order.symbol,
                order.side, order.price, order.quantity, order.cumQty, 0, keepsPriority, order.status, order.stopPrice));
            publishMarketData(state);
            return;
        }
        order.quantity = newQuantity;
        order.leavesQty = newLeaves;
        if (!keepsPriority) {
            order.prioritySeq = priority(order);
            order.showPeak();
        } else if (order.isIceberg()) {
            order.peak = Math.min(order.peak, order.leavesQty);
        }
        emit(new Event.OrderReplaced(seq(), now, order.orderId, participant, order.clOrdId, previous, order.symbol,
            order.side, order.price, order.quantity, order.cumQty, order.leavesQty, keepsPriority, order.status, order.stopPrice));
        if (order.held) {
            state.held.put(order.prioritySeq, order);
        } else if (inBook) {
            Breach breach = null;
            if (state.phase.isContinuous() && priceChanged) {
                breach = matchAggressor(state, order);
                order.showPeak(); // as for a new order: whatever rests after trading shows a fresh peak
            }
            if (order.isWorking()) state.book.add(order);
            if (order.isWorking()) interruptFor(state, breach);
        }
        publishMarketData(state);
        triggerStops(state);
    }

    /**
     * Amends a midpoint peg's quantity or limit. It keeps its time priority only if it stays where
     * it is pegged and its quantity does not go up; at a new price it may trade, as a new order would.
     */
    private void amendPeg(InstrumentState state, Order order, String newClOrdId, long newQuantity, long newLeaves,
                          long extra, BigDecimal newLimit) {
        BigDecimal target = pegPrice(state, order.side, newLimit);
        boolean moves = target == null ? order.price != null : order.price == null || target.compareTo(order.price) != 0;
        boolean keepsPriority = !moves && newQuantity <= order.quantity;
        boolean inBook = state.book.contains(order);
        if (inBook) state.book.remove(order);
        if (reserves(order)) reserve(order, extra);
        String previous = order.clOrdId;
        adoptClOrdId(order, newClOrdId);
        order.pegLimit = newLimit;
        order.price = target;
        if (newQuantity <= order.usedQty()) {
            endByAmend(order, newQuantity);
            state.pegs.remove(order.orderId);
            emit(new Event.OrderReplaced(seq(), now, order.orderId, order.participant, order.clOrdId, previous, order.symbol,
                order.side, order.price, order.quantity, order.cumQty, 0, keepsPriority, order.status, null));
            publishMarketData(state);
            return;
        }
        order.quantity = newQuantity;
        order.leavesQty = newLeaves;
        if (!keepsPriority) order.prioritySeq = hiddenPriority();
        emit(new Event.OrderReplaced(seq(), now, order.orderId, order.participant, order.clOrdId, previous, order.symbol,
            order.side, order.price, order.quantity, order.cumQty, order.leavesQty, keepsPriority, order.status, null));
        if (target != null) {
            Breach breach = moves ? matchAggressor(state, order) : null;
            if (order.isWorking()) state.book.add(order);
            if (order.isWorking()) interruptFor(state, breach);
        }
        publishMarketData(state);
        triggerStops(state);
    }

    /**
     * An amend to at most the quantity already used up ends the order. At or below the filled
     * quantity it is Filled with OrderQty = CumQty (FIX 4.4 matrices, C.3.b). Above that, only
     * busted quantity made it end: nothing is left to fill, but it was not filled either, so it is
     * Cancelled, with the quantity asked for.
     */
    private static void endByAmend(Order order, long newQuantity) {
        order.quantity = Math.max(newQuantity, order.cumQty);
        order.leavesQty = 0;
        order.status = order.cumQty >= order.quantity ? OrderStatus.FILLED : OrderStatus.CANCELLED;
    }

    /**
     * Ends today's trading: moves the clock through the close (running the closing call and auction)
     * and through a closing volatility interruption, then expires GTD orders due today that are
     * still working (their expire time was after the close). Does nothing more when called again.
     * {@link #nextDay()} starts with this; calling it first lets a caller see the day's final state.
     *
     * @throws IllegalStateException if an instrument's closing auction is in an extended volatility
     *                               interruption (the clock has moved through the close by then)
     */
    public void closeDay() {
        try {
            closeDayNow();
        } finally {
            settleRisk();
        }
    }

    private void closeDayNow() {
        // Through the close, and through the post-market session if there is one.
        LocalTime end = schedule().postMarket() != null ? schedule().postMarket() : schedule().close();
        if (schedulePhase != Phase.CLOSED || now.isBefore(end)) advanceTo(now.isAfter(end) ? now : end);
        // A closing auction in a volatility interruption closes when the interruption ends.
        while (true) {
            LocalTime ends = null;
            for (InstrumentState state : states.values()) {
                if (state.phase != Phase.CLOSED && state.interruptionEnds != null
                    && (ends == null || state.interruptionEnds.isAfter(ends))) {
                    ends = state.interruptionEnds;
                }
            }
            if (ends == null) break;
            advanceTo(ends);
        }
        for (InstrumentState state : states.values()) {
            if (state.phase != Phase.CLOSED) {
                throw new IllegalStateException(state.instrument.symbol() + " has not closed (" + state.phase
                    + "): its closing auction is in an extended volatility interruption; resume it first");
            }
        }
        java.util.Set<InstrumentState> changed = new java.util.LinkedHashSet<>();
        for (Order order : new ArrayList<>(ordersById.values())) {
            // Due today, or tomorrow at or before the session starts: no longer valid when it does.
            boolean due = order.expireDay <= day || order.expireDay == day + 1 && order.expireAt != null
                && !order.expireAt.isAfter(config.startTime());
            if (order.isWorking() && order.tif == TimeInForce.GTD && due) {
                terminate(order, CancelReason.EXPIRED, null);
                changed.add(states.get(order.symbol));
            }
        }
        changed.forEach(this::publishMarketData);
    }

    /**
     * Ends the trading day and starts the next one at the venue's start time. It first ends today with
     * {@link #closeDay()}: DAY orders have expired at the close, GTD orders due today now. GTC
     * orders, stops and GTD orders for a later day carry over with their priority. Each
     * instrument's reference price (for auctions and the static price range) is its last price of
     * the day, normally the closing auction price; statistics and message rate windows start
     * afresh, and trades of earlier days can no longer be busted. Positions carry over.
     */
    public void nextDay() {
        try {
            nextDayNow();
        } finally {
            settleRisk();
        }
    }

    private void nextDayNow() {
        closeDay();
        // A replay whose day ended with messages left (due after the close): they are not played on another day.
        for (ReplayState replay : replays) {
            if (replay.spec.day() == day && !replay.finished) {
                replay.skip("dayEnded", replay.spec.messages().size() - replay.index);
                replay.index = replay.spec.messages().size();
                finish(replay);
            }
        }
        // The ClOrdIDs of finished orders may be used again tomorrow; working orders keep theirs.
        for (Map.Entry<String, Map<String, Order>> byParticipant : ordersByClOrdId.entrySet()) {
            Map<String, Order> earlier = earlierClOrdIds.computeIfAbsent(byParticipant.getKey(), id -> new HashMap<>());
            byParticipant.getValue().entrySet().removeIf(entry -> {
                if (entry.getValue().isWorking()) return false;
                earlier.put(entry.getKey(), entry.getValue());
                return true;
            });
        }
        day++;
        now = config.startTime();
        schedulePhase = schedule().phaseAt(now);
        messageTimes.clear();
        executedToday.clear(); // credit limits are daily: executions start again, open orders carry over
        duplicateRuns.clear();
        trades.clear();
        firstTradeToday = nextTradeId;
        marketHalt = 0;
        marketLevelReached = 0;
        marketHaltEnds = null;
        indexLow = null;
        emit(new Event.DayStarted(seq(), now, day));
        for (InstrumentState state : states.values()) {
            BigDecimal close = state.closePrice != null ? state.closePrice : state.last;
            if (close != null) state.previousClose = close;
            state.staticReference = state.referencePrice;
            state.openPrice = null;
            state.closePrice = null;
            state.high = null;
            state.low = null;
            state.last = null;
            state.volume = 0;
            state.trades = 0;
            state.notional = BigDecimal.ZERO;
            state.lastAuction = null;
            state.lastIndication = null;
            state.tradePrices.clear();
            state.luldReference = null;
            state.lowerBand = null;
            state.upperBand = null;
            state.lastBand = null;
            state.lastShortFloor = null;
            state.uncrossPrice = null;
            state.pauseBand = null;
            state.luldPause = false;
            if (schedulePhase == Phase.CONTINUOUS) releaseHeld(state); // regular-hours orders held overnight
            if (schedulePhase == Phase.CONTINUOUS && crossed(state)) {
                // A Level 3 halt left the book crossed (no closing auction), and the day starts after the
                // open: the instrument opens through the opening auction it would otherwise skip.
                changePhase(state, Phase.OPENING_CALL);
                if (auction(state, AuctionType.OPENING)) changePhase(state, Phase.CONTINUOUS);
            } else {
                changePhase(state, schedulePhase);
            }
            restoreShortSales(state);
            // As at the pre-market's start: extended-hours orders crossed during a Level 3 halt meet first.
            if (state.phase == Phase.PRE_MARKET && crossed(state)) uncross(state, AuctionType.REOPENING);
            publishMarketData(state);
        }
        for (FlowState flow : flows) flow.next = firstTick(flow.spec);
        sessionChanged();
    }

    /** Whether the best bid is at or above the best offer (hidden orders included). */
    private static boolean crossed(InstrumentState state) {
        BigDecimal bid = state.book.bestPrice(Side.BUY);
        BigDecimal ask = state.book.bestPrice(Side.SELL);
        return bid != null && ask != null && bid.compareTo(ask) >= 0;
    }

    /** A flow's first tick of the day, one interval after the start; null if that is past midnight. */
    private LocalTime firstTick(Flow flow) {
        LocalTime next = now.plus(flow.every());
        return next.isAfter(now) ? next : null;
    }

    /** The venue-wide session by the schedule (opening call, continuous, closing call, closed), whatever single instruments do. */
    public Phase sessionPhase() {
        return schedulePhase;
    }

    /** The trading day: 1 until {@link #nextDay()} is called. */
    public int day() {
        return day;
    }

    /** Stops continuous trading in one instrument; orders collect for a re-opening auction. */
    public void halt(String symbol) {
        try {
            haltNow(symbol);
        } finally {
            settleRisk();
        }
    }

    private void haltNow(String symbol) {
        InstrumentState state = state(symbol);
        if (state.phase != Phase.CONTINUOUS) {
            throw new IllegalStateException(symbol + " can only be halted during continuous trading (now " + state.phase + ")");
        }
        state.halted = true;
        changePhase(state, Phase.HALTED);
        publishMarketData(state);
    }

    /**
     * Ends a halt: in continuous trading the instrument re-opens through an auction. Also ends an
     * extended volatility interruption, with its price determination at whatever price the book gives.
     */
    public void resume(String symbol) {
        try {
            resumeNow(symbol);
        } finally {
            settleRisk();
        }
    }

    private void resumeNow(String symbol) {
        InstrumentState state = state(symbol);
        if (marketHalt != 0 && state.halted) {
            throw new IllegalStateException(symbol + " cannot resume during a market-wide circuit breaker halt (Level "
                + marketHalt + (marketHaltEnds == null ? ", for the rest of the day)" : ", until " + marketHaltEnds + ")"));
        }
        if (state.phase == Phase.VOLATILITY_INTERRUPTION && state.interruptionEnds == null) {
            finishInterruption(state);
            return;
        }
        if (!state.halted) {
            throw new IllegalStateException(symbol + " is neither halted nor in an extended volatility interruption");
        }
        state.halted = false;
        if (schedulePhase == Phase.CONTINUOUS) {
            if (auction(state, AuctionType.REOPENING)) changePhase(state, Phase.CONTINUOUS);
            triggerStops(state);
        } else {
            changePhase(state, schedulePhase);
        }
        publishMarketData(state);
    }

    /**
     * Halts the whole market as a market-wide circuit breaker of {@code level} 1, 2 or 3 would (NYSE
     * Rule 7.12), without the index declining: every instrument in regular trading hours stops, and
     * orders collect. Level 1 and 2 halt for 15 minutes, then each instrument re-opens through an
     * auction; Level 3 halts for the rest of the day, with no closing auction.
     *
     * @throws IllegalArgumentException if the level is not 1, 2 or 3
     * @throws IllegalStateException    outside continuous trading hours, if this level or a higher one
     *                                  was already reached today, or for Level 1 or 2 after the cutoff
     *                                  35 minutes before the closing call (3:25 p.m.)
     */
    public void marketWideHalt(int level) {
        try {
            marketWideHaltNow(level);
        } finally {
            settleRisk();
        }
    }

    private void marketWideHaltNow(int level) {
        if (level < 1 || level > 3) throw new IllegalArgumentException("Circuit breaker level must be 1, 2 or 3, not " + level);
        String problem = marketHaltProblem(level);
        if (problem != null) throw new IllegalStateException(problem);
        haltMarket(level, null, null);
    }

    /** The level of the market-wide circuit breaker halt in effect: 0 if none. A Level 3 halt stays until the next day starts. */
    public int marketWideHalt() {
        return marketHalt;
    }

    /** Whether the symbol, halted by the market-wide circuit breaker before it opened, opens through the opening auction when the halt ends. */
    public boolean opensAfterMarketHalt(String symbol) {
        InstrumentState state = state(symbol);
        return state.marketHalted && state.resumeAuction == AuctionType.OPENING;
    }

    /** Whether the symbol is halted by the market-wide circuit breaker (not only by the operator). */
    public boolean marketHalted(String symbol) {
        return state(symbol).marketHalted;
    }

    /** When the Level 1 or 2 market-wide halt in effect ends; null if none (or Level 3, which lasts the day). */
    public LocalTime marketWideHaltEnds() {
        return marketHaltEnds;
    }

    /** Why a circuit breaker of this level would not halt now; null if it would. */
    private String marketHaltProblem(int level) {
        if (schedulePhase != Phase.CONTINUOUS) {
            return "A market-wide circuit breaker halts only during continuous trading hours (now " + schedulePhase + ")";
        }
        if (level <= marketLevelReached) {
            return "Circuit breaker Level " + marketLevelReached + " was already reached today; each level halts once a day";
        }
        if (level < 3 && now.isAfter(marketHaltCutoff())) {
            return "Circuit breaker Level " + level + " halts only up to " + marketHaltCutoff() + "; only Level 3 halts after";
        }
        return null;
    }

    /** Level 1 and 2 declines halt only up to and including this time: 35 minutes before the closing call. */
    private LocalTime marketHaltCutoff() {
        long nanos = schedule().closingCall().toNanoOfDay() - MARKET_HALT_CUTOFF.toNanos();
        return LocalTime.ofNanoOfDay(Math.max(0, nanos));
    }

    /**
     * The circuit breaker index's low today against its previous close: halts the market at the
     * highest level the decline reaches, if that level has not been reached today. A Level 1 or 2
     * decline after the cutoff halts nothing (and that level no longer halts today).
     */
    private void checkCircuitBreaker() {
        if (indexLow == null || schedulePhase != Phase.CONTINUOUS) return;
        BigDecimal base = states.get(config.circuitBreakerIndex()).previousClose;
        if (base == null || base.signum() <= 0) return;
        int level = 0;
        for (int i = 0; i < MARKET_DECLINES.length; i++) {
            if (indexLow.compareTo(marketTrigger(base, i)) <= 0) level = i + 1;
        }
        if (level <= marketLevelReached) return;
        if (level < 3 && now.isAfter(marketHaltCutoff())) {
            marketLevelReached = level;
            return;
        }
        haltMarket(level, indexLow, base);
    }

    /** The index value at which circuit breaker level {@code i + 1} triggers: the decline from {@code base}, unrounded. */
    private static BigDecimal marketTrigger(BigDecimal base, int i) {
        return base.multiply(BigDecimal.valueOf(100 - MARKET_DECLINES[i])).movePointLeft(2);
    }

    /**
     * Halts every instrument that is trading: continuous trading, volatility interruptions (whose
     * auction gives way to the re-opening after the halt) and Limit Up-Limit Down pauses. Instruments
     * already halted by the operator stay halted when the market-wide halt ends.
     */
    private void haltMarket(int level, BigDecimal price, BigDecimal previousClose) {
        marketLevelReached = level;
        marketHalt = level;
        if (level == 3) {
            marketHaltEnds = null;
        } else {
            long end = now.toNanoOfDay() + MARKET_HALT.toNanos();
            marketHaltEnds = end > LocalTime.MAX.toNanoOfDay() ? LocalTime.MAX : LocalTime.ofNanoOfDay(end);
        }
        emit(new Event.MarketWideHalt(seq(), now, level, config.circuitBreakerIndex(), price, previousClose, marketHaltEnds));
        for (InstrumentState state : states.values()) {
            if (level == 3) state.lastIndication = null; // no auction follows a Level 3 halt
            if (state.halted || state.phase == Phase.CLOSED) continue;
            // An instrument that has not opened yet (the opening auction is still to run, or a volatility
            // interruption is extending it) opens after the halt.
            state.resumeAuction = state.phase == Phase.OPENING_CALL
                || state.phase == Phase.VOLATILITY_INTERRUPTION && state.interrupted == AuctionType.OPENING
                ? AuctionType.OPENING : AuctionType.REOPENING;
            state.interruptionEnds = null;
            state.interrupted = null;
            state.luldPause = false; // its band stays: the reference if the re-opening does not trade
            state.halted = true;
            state.marketHalted = true;
            changePhase(state, Phase.HALTED);
            publishMarketData(state);
        }
        sessionChanged();
    }

    /** A Level 1 or 2 halt ends: each instrument it halted re-opens through an auction. */
    private void endMarketHalt() {
        marketHalt = 0;
        marketHaltEnds = null;
        for (InstrumentState state : states.values()) {
            // A re-opening can reach the next level: the instruments not yet re-opened stay halted.
            if (!state.marketHalted || marketHalt != 0) continue;
            AuctionType type = state.resumeAuction;
            state.marketHalted = false;
            state.halted = false;
            state.resumeAuction = null;
            if (auction(state, type)) changePhase(state, Phase.CONTINUOUS);
            publishMarketData(state);
            triggerStops(state);
        }
        sessionChanged();
    }

    /** Clears a Level 1 or 2 halt still running at the closing call: its instruments join the closing call. */
    private void clearMarketHalt() {
        marketHalt = 0;
        marketHaltEnds = null;
        for (InstrumentState state : states.values()) {
            if (!state.marketHalted) continue;
            state.marketHalted = false;
            state.halted = false;
            state.resumeAuction = null;
        }
    }

    /**
     * Cancels a trade after the fact, as venues do for erroneous trades (a trade bust). Both
     * participants' positions and the instrument's volume, VWAP, high, low and last price no longer
     * count it. The busted quantity is not put back on the book, as at Xetra (mistrades), CME and
     * Nasdaq (clearly erroneous trades): each order's cumQty drops, its leavesQty stays, and an
     * order that is done stays done. Allowed in any phase, including after the close. Auction
     * prices, price range references and stops already triggered are not rewound.
     */
    public void bust(long tradeId) {
        try {
            bustNow(tradeId);
        } finally {
            settleRisk();
        }
    }

    private void bustNow(long tradeId) {
        TradeRecord trade = trades.get(tradeId);
        if (trade == null && tradeId > 0 && tradeId < firstTradeToday) {
            throw new IllegalStateException("Trade " + tradeId + " was on an earlier day; only today's trades can be busted");
        }
        if (trade == null) throw new IllegalArgumentException("Unknown trade " + tradeId);
        if (trade.busted) throw new IllegalStateException("Trade " + tradeId + " is already busted");
        trade.busted = true;
        InstrumentState state = states.get(trade.symbol);
        positions.computeIfAbsent(trade.buy.participant, id -> new TreeMap<>()).merge(trade.symbol, -trade.quantity, Long::sum);
        positions.computeIfAbsent(trade.sell.participant, id -> new TreeMap<>()).merge(trade.symbol, trade.quantity, Long::sum);
        state.volume -= trade.quantity;
        state.trades--;
        state.notional = state.notional.subtract(trade.price.multiply(BigDecimal.valueOf(trade.quantity)));
        recomputeHighLowLast(state);
        emit(new Event.TradeBusted(seq(), now, tradeId, trade.symbol, trade.price, trade.quantity, trade.buy.orderId,
            trade.sell.orderId, trade.buy.participant, trade.sell.participant));
        int scale = state.instrument.priceScale();
        for (Order order : List.of(trade.buy, trade.sell)) {
            order.bust(trade.quantity, trade.price);
            emit(new Event.FillBusted(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol, order.side,
                tradeId, trade.price, trade.quantity, order.cumQty, order.leavesQty, order.avgPrice(scale), order.status));
        }
    }

    /**
     * Corrects a trade's price after the fact, as venues do instead of a bust when the trade should
     * stand at another price (a trade price adjustment). Quantity, positions and the orders' status
     * and leaves stay as they are; each order's average price, the instrument's VWAP, high, low and
     * last price change. Allowed in any phase for today's trades that are not busted, and more than
     * once. As with a bust, auction prices, price range references and triggered stops are not rewound.
     */
    public void correct(long tradeId, BigDecimal price) {
        try {
            correctNow(tradeId, price);
        } finally {
            settleRisk();
        }
    }

    private void correctNow(long tradeId, BigDecimal price) {
        TradeRecord trade = trades.get(tradeId);
        if (trade == null && tradeId > 0 && tradeId < firstTradeToday) {
            throw new IllegalStateException("Trade " + tradeId + " was on an earlier day; only today's trades can be corrected");
        }
        if (trade == null) throw new IllegalArgumentException("Unknown trade " + tradeId);
        if (trade.busted) throw new IllegalStateException("Trade " + tradeId + " is busted");
        InstrumentState state = states.get(trade.symbol);
        if (price == null || price.signum() <= 0 || !state.instrument.isOnTick(price)) {
            throw new IllegalArgumentException("Corrected price " + (price == null ? null : price.toPlainString())
                + " must be positive and a multiple of the tick "
                + (price == null || price.signum() <= 0 ? state.instrument.tickText() : state.instrument.tickTextAt(price)));
        }
        price = state.instrument.normalise(price);
        if (price.compareTo(trade.price) == 0) throw new IllegalArgumentException("Trade " + tradeId + " is already at " + price.toPlainString());
        BigDecimal old = trade.price;
        trade.price = price;
        state.notional = state.notional.add(price.subtract(old).multiply(BigDecimal.valueOf(trade.quantity)));
        recomputeHighLowLast(state);
        emit(new Event.TradeCorrected(seq(), now, tradeId, trade.symbol, old, price, trade.quantity, trade.buy.orderId,
            trade.sell.orderId, trade.buy.participant, trade.sell.participant));
        int scale = state.instrument.priceScale();
        for (Order order : List.of(trade.buy, trade.sell)) {
            order.correct(trade.quantity, old, price);
            emit(new Event.FillCorrected(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol, order.side,
                tradeId, old, price, trade.quantity, order.cumQty, order.leavesQty, order.avgPrice(scale), order.status));
        }
    }

    /** High, low and last price from the day's last-sale eligible trades that stand, at their current prices. */
    private void recomputeHighLowLast(InstrumentState state) {
        state.high = null;
        state.low = null;
        state.last = null;
        for (TradeRecord other : trades.values()) {
            if (other.busted || other.volumeOnly || !other.symbol.equals(state.instrument.symbol())) continue;
            state.high = state.high == null || other.price.compareTo(state.high) > 0 ? other.price : state.high;
            state.low = state.low == null || other.price.compareTo(state.low) < 0 ? other.price : state.low;
            state.last = other.price;
        }
    }

    /** Cancels every working order of a participant (kill switch, cancel-on-disconnect). */
    public int cancelAll(String participant, CancelReason reason) {
        return cancelAll(participant, reason, null, null);
    }

    /**
     * Cancels the participant's working orders, optionally only in one instrument and/or on one side.
     * Returns how many were cancelled.
     */
    public int cancelAll(String participant, CancelReason reason, String symbol, Side side) {
        try {
            return cancelAllNow(participant, reason, symbol, side);
        } finally {
            settleRisk();
        }
    }

    private int cancelAllNow(String participant, CancelReason reason, String symbol, Side side) {
        if (symbol != null) state(symbol);
        List<Order> working = new ArrayList<>();
        for (Order order : ordersById.values()) {
            if (order.participant.equals(participant) && order.isWorking()
                && (symbol == null || order.symbol.equals(symbol)) && (side == null || order.side == side)
                // The owner's mass cancel is a cancel request: auction-only orders past their cutoff stay.
                && !((reason == CancelReason.MASS_CANCEL || reason == CancelReason.RISK_LIMIT || reason == CancelReason.KILL_SWITCH)
                    && cancelCutoff(order) != null)) {
                working.add(order);
            }
        }
        for (Order order : working) {
            terminate(order, reason, null);
            publishMarketData(states.get(order.symbol));
        }
        return working.size();
    }

    // ------------------------------------------------------------------ quotes

    /** Each participant's quote per instrument and side: participant \0 symbol \0 side → order id. */
    private final Map<String, Long> quoteSides = new LinkedHashMap<>();
    private final java.util.Set<Long> quoteOrders = new java.util.HashSet<>();
    /** The participant whose mass quote or quote cancel is being applied, else null. */
    private String quoting;
    /** A quote side is being replaced: quantity limits apply to its new open size. */
    private boolean quoteReplace;
    /** The participant's own quote the side being set would meet: withdrawn once that side is accepted. */
    private Order quoteContra;

    /** The size of the quote side being set; recorded once the venue accepts it. */
    private Long quoteSize;

    /** Records the quote side the venue just accepted (new or replaced), before it can trade. */
    private void noteQuoteSide(Order order) {
        Long size = quoteSize;
        quoteSize = null;
        if (size == null) return;
        quotedSize.put(order.orderId, size);
        quoteSides.put(quoteKey(order.participant, order.symbol, order.side), order.orderId);
        quoteOrders.add(order.orderId);
    }

    private void withdrawQuoteContra() {
        Order contra = quoteContra;
        quoteContra = null;
        if (contra == null || !contra.isWorking()) return;
        terminate(contra, CancelReason.SELF_TRADE, null);
        publishMarketData(states.get(contra.symbol));
    }

    /**
     * While a mass quote or quote cancel is applied, the participant it is for: the order events it
     * causes for that participant's own quotes (accepted, replaced, rejected, withdrawn) are answered
     * by {@link Event.QuoteAcknowledged} or the cancel's count instead. Fills are not.
     */
    public String quoting() {
        return quoting;
    }

    // ------------------------------------------------------------------ market maker protection

    /** One counted quote fill. */
    private record QuoteFill(LocalTime time, long quantity, long percent) {
    }

    /** Recent quote fills per participant \0 symbol, oldest first. */
    private final Map<String, java.util.ArrayDeque<QuoteFill>> quoteFills = new LinkedHashMap<>();
    /** Participant \0 symbol with new quote fills to check. */
    private final java.util.Set<String> quoteFillsToCheck = new java.util.LinkedHashSet<>();
    /** Participant \0 symbol where the protection tripped: quotes refused until reset. */
    private final java.util.Set<String> protectionTripped = new java.util.HashSet<>();
    /** Each quote side's size as last quoted, for the percentage of quote. */
    private final Map<Long, Long> quotedSize = new HashMap<>();

    private void noteQuoteFills(Event event) {
        if (event instanceof Event.DayStarted) {
            quoteFills.clear();
            quoteFillsToCheck.clear();
            protectionTripped.clear();
            return;
        }
        // Auction fills do not count (T7), nor trades between the participant's own orders (Cboe).
        if (!(event instanceof Event.Trade trade) || trade.auction() != null || trade.buyer().equals(trade.seller())) return;
        noteQuoteFill(trade, trade.buyer(), trade.buyOrderId());
        noteQuoteFill(trade, trade.seller(), trade.sellOrderId());
    }

    private void noteQuoteFill(Event.Trade trade, String participant, long orderId) {
        if (!quoteOrders.contains(orderId)) return;
        Participant owner = participants.get(participant);
        if (owner == null || owner.quoteProtection() == null) return;
        long quoted = Math.max(1, quotedSize.getOrDefault(orderId, trade.quantity()));
        long percent = Math.round(100.0 * trade.quantity() / quoted);
        String key = participant + '\0' + trade.symbol();
        quoteFills.computeIfAbsent(key, k -> new java.util.ArrayDeque<>()).add(new QuoteFill(now, trade.quantity(), percent));
        quoteFillsToCheck.add(key);
    }

    /** Trips the protection where a count is over its limit; returns whether any quotes were withdrawn. */
    private boolean settleQuoteProtection() {
        boolean withdrew = false;
        while (!quoteFillsToCheck.isEmpty()) {
            String key = quoteFillsToCheck.iterator().next();
            quoteFillsToCheck.remove(key);
            int split = key.indexOf('\0');
            String participant = key.substring(0, split);
            String symbol = key.substring(split + 1);
            QuoteProtection protection = participants.get(participant).quoteProtection();
            java.util.ArrayDeque<QuoteFill> fills = quoteFills.get(key);
            LocalTime last = fills.peekLast().time();
            // A window reaching back past midnight starts at midnight (LocalTime.minus would wrap around).
            LocalTime from = protection.window().compareTo(java.time.Duration.ofNanos(last.toNanoOfDay())) >= 0
                ? LocalTime.MIN : last.minus(protection.window());
            while (!fills.isEmpty() && fills.peekFirst().time().isBefore(from)) fills.removeFirst();
            long volume = 0;
            long percent = 0;
            for (QuoteFill fill : fills) {
                volume += fill.quantity();
                percent += fill.percent();
            }
            String limit = protection.volume() > 0 && volume > protection.volume() ? "volume " + volume + " > " + protection.volume()
                : protection.fills() > 0 && fills.size() > protection.fills() ? "fills " + fills.size() + " > " + protection.fills()
                : protection.percent() > 0 && percent > protection.percent() ? "percent " + percent + " > " + protection.percent()
                : null;
            if (limit == null) continue;
            fills.clear(); // the statistics start again from zero (T7)
            protectionTripped.add(key);
            emit(new Event.QuoteProtectionTriggered(seq(), now, participant, symbol, limit));
            for (Side side : Side.values()) {
                Order order = workingQuote(participant, symbol, side);
                if (order == null) continue;
                terminate(order, CancelReason.QUOTE_PROTECTION, null);
                withdrew = true;
            }
            publishMarketData(states.get(symbol));
        }
        return withdrew;
    }

    /** Lets the participant quote again where its market maker protection tripped. */
    private void resetQuoteProtection(String participant) {
        // The statistics already started again when it tripped; a reset only lifts the trip.
        boolean any = protectionTripped.removeIf(key -> key.startsWith(participant + '\0'));
        emit(new Event.QuoteProtectionReset(seq(), now, participant, any));
    }

    /** Whether the participant has a quote side still working. */
    public boolean hasWorkingQuotes(String participant) {
        for (Long id : quoteSides.values()) {
            Order order = ordersById.get(id);
            if (order != null && order.isWorking() && order.participant.equals(participant)) return true;
        }
        return false;
    }

    /** Whether the order is one side of a quote. */
    public boolean isQuote(long orderId) {
        return quoteOrders.contains(orderId);
    }

    /**
     * A mass quote: for each entry, the participant's quote in that instrument is set side by side.
     * A quote side is a day limit order; a new one replaces the previous one, keeping its time
     * priority if the price is the same and the new size is not more than what is left (T7 quote
     * entry), and size 0 withdraws it. A side that would trade with the participant's own quote on
     * the other side first withdraws that quote (T7). A rejected entry withdraws the participant's
     * quotes in that instrument on the sides it named (as CME and Cboe do), so a client never keeps
     * a stale quote it thinks it replaced. Ends with {@link Event.QuoteAcknowledged}.
     */
    public List<QuoteResult> quote(String participant, String quoteId, List<QuoteEntry> entries) {
        return quote(participant, quoteId, entries, false);
    }

    /**
     * As {@link #quote(String, String, List)}; with {@code resetProtection} first lifts the
     * participant's tripped market maker protection (CME's MMProtectionReset on a mass quote).
     */
    public List<QuoteResult> quote(String participant, String quoteId, List<QuoteEntry> entries, boolean resetProtection) {
        if (resetProtection) resetQuoteProtection(participant);
        List<QuoteResult> results = new ArrayList<>();
        quoting = participant;
        try {
            for (QuoteEntry entry : entries) results.add(quoteEntry(participant, quoteId, entry));
        } finally {
            quoting = null;
            settleRisk();
        }
        emit(new Event.QuoteAcknowledged(seq(), now, participant, quoteId, List.copyOf(results)));
        return results;
    }

    private QuoteResult quoteEntry(String participant, String quoteId, QuoteEntry entry) {
        String symbol = entry.symbol();
        if (symbol == null || !states.containsKey(symbol)) {
            return new QuoteResult(entry.entryId(), symbol, RejectCode.UNKNOWN_SYMBOL, "Unknown symbol " + symbol);
        }
        RejectCode code = null;
        String problem = null;
        if (protectionTripped.contains(participant + '\0' + symbol)) {
            code = RejectCode.QUOTE_PROTECTION;
            problem = "Market maker protection tripped in " + symbol + ": reset it to quote again";
        } else if (!entry.namesBid() && !entry.namesOffer()) {
            code = RejectCode.INVALID_QUANTITY;
            problem = "A quote entry needs a bid or an offer";
        }
        for (Side side : Side.values()) {
            if (problem != null) break;
            BigDecimal price = side == Side.BUY ? entry.bidPrice() : entry.offerPrice();
            Long size = side == Side.BUY ? entry.bidSize() : entry.offerSize();
            if (!(side == Side.BUY ? entry.namesBid() : entry.namesOffer())) continue;
            String name = side == Side.BUY ? "bid" : "offer";
            if (size == null || size < 0) {
                code = RejectCode.INVALID_QUANTITY;
                problem = "The " + name + " needs a size that is a whole number, 0 or more (0 withdraws it)";
            } else if (size > 0 && (price == null || price.signum() <= 0)) {
                code = RejectCode.INVALID_PRICE;
                problem = "The " + name + " needs a price above zero";
            }
        }
        if (problem == null && entry.bidSize() != null && entry.bidSize() > 0 && entry.offerSize() != null
            && entry.offerSize() > 0 && entry.bidPrice().compareTo(entry.offerPrice()) >= 0) {
            code = RejectCode.CROSSED_QUOTE;
            problem = "The bid " + entry.bidPrice().toPlainString() + " is not below the offer " + entry.offerPrice().toPlainString();
        }
        java.util.Set<Side> placed = java.util.EnumSet.noneOf(Side.class);
        if (problem == null) {
            // Bid first, unless the new bid would meet the current offer, which this entry moves too:
            // then the offer moves away first (it cannot meet the new bid, as the entry is not crossed).
            Order offer = workingQuote(participant, symbol, Side.SELL);
            boolean offerFirst = entry.namesOffer() && entry.bidSize() != null && entry.bidSize() > 0 && offer != null
                && offer.price != null && entry.bidPrice().compareTo(offer.price) >= 0;
            for (Side side : offerFirst ? new Side[] {Side.SELL, Side.BUY} : Side.values()) {
                if (!(side == Side.BUY ? entry.namesBid() : entry.namesOffer())) continue;
                Order before = workingQuote(participant, symbol, side);
                Event.OrderRejected refused = quoteSide(participant, quoteId, entry, side);
                Order after = workingQuote(participant, symbol, side);
                if (refused == null && after != null && after != before) placed.add(side);
                if (refused != null) {
                    code = refused.code();
                    problem = (side == Side.BUY ? "bid: " : "offer: ") + refused.text();
                    break;
                }
                // Its own fills tripped the protection: the venue pulled the quotes, the other side is not set.
                if (protectionTripped.contains(participant + '\0' + symbol)) {
                    code = RejectCode.QUOTE_PROTECTION;
                    problem = "Market maker protection tripped in " + symbol + " by this entry's fills: reset it to quote again";
                    break;
                }
            }
        }
        if (problem == null) return new QuoteResult(entry.entryId(), symbol, null, null);
        // A side this entry has just placed goes whatever the cutoff: the entry as a whole is rejected.
        if (entry.namesBid()) withdrawQuote(participant, symbol, Side.BUY, CancelReason.REQUESTED, placed.contains(Side.BUY));
        if (entry.namesOffer()) withdrawQuote(participant, symbol, Side.SELL, CancelReason.REQUESTED, placed.contains(Side.SELL));
        return new QuoteResult(entry.entryId(), symbol, code, problem);
    }

    /** Sets one side; returns the venue's refusal (as an order reject) or null. */
    private Event.OrderRejected quoteSide(String participant, String quoteId, QuoteEntry entry, Side side) {
        String symbol = entry.symbol();
        BigDecimal price = side == Side.BUY ? entry.bidPrice() : entry.offerPrice();
        long size = side == Side.BUY ? entry.bidSize() : entry.offerSize();
        String clOrdId = quoteId + ":" + entry.entryId() + ":" + (side == Side.BUY ? "B" : "S");
        Order current = workingQuote(participant, symbol, side);
        int mark = events.size();
        if (size == 0) {
            if (current != null) cancel(participant, current.clOrdId, clOrdId);
        } else {
            // The own quote this side would meet (now, or held for the open) is withdrawn once the venue
            // has accepted this side, never for a side it refuses.
            Order contra = workingQuote(participant, symbol, side.opposite());
            quoteContra = contra != null && contra.price != null
                && (side == Side.BUY ? price.compareTo(contra.price) >= 0 : price.compareTo(contra.price) <= 0) ? contra : null;
            quoteSize = size;
            try {
                if (current != null) {
                    // The size is the new open quantity: what is used (traded, or traded and busted) plus it.
                    quoteReplace = true;
                    replace(participant, current.clOrdId, clOrdId, current.usedQty() + size, price, null);
                } else {
                    submit(new NewOrder(participant, clOrdId, symbol, side, OrderType.LIMIT, TimeInForce.DAY,
                        size, price, null, 0, null, null, null, 0, false, null, false));
                }
            } finally {
                quoteReplace = false;
                quoteContra = null;
                quoteSize = null;
            }
        }
        for (Event event : events.subList(mark, events.size())) {
            if (event instanceof Event.OrderRejected rejected && rejected.participant().equals(participant)
                && clOrdId.equals(rejected.clOrdId())) {
                return rejected;
            }
            if (event instanceof Event.CancelRejected rejected && rejected.participant().equals(participant)
                && clOrdId.equals(rejected.clOrdId())) {
                return new Event.OrderRejected(rejected.seq(), rejected.time(), participant, clOrdId, symbol, side,
                    rejected.code(), rejected.text());
            }
        }
        return null;
    }

    private Order workingQuote(String participant, String symbol, Side side) {
        Long id = quoteSides.get(quoteKey(participant, symbol, side));
        Order order = id == null ? null : ordersById.get(id);
        return order != null && order.isWorking() ? order : null;
    }

    private void withdrawQuote(String participant, String symbol, Side side, CancelReason reason, boolean evenPastCutoff) {
        Order order = workingQuote(participant, symbol, side);
        // Past its cancel cutoff a quote cannot be withdrawn on request, as an order cannot be cancelled.
        if (order == null || !evenPastCutoff && reason == CancelReason.REQUESTED && cancelCutoff(order) != null) return;
        terminate(order, reason, null);
        publishMarketData(states.get(symbol));
    }

    private static String quoteKey(String participant, String symbol, Side side) {
        return participant + '\0' + symbol + '\0' + side;
    }

    /**
     * Withdraws the participant's working quotes, in the given instruments or (empty) all of them
     * (FIX QuoteCancel; also on disconnect, where quotes always go). Returns how many quote sides
     * were withdrawn.
     */
    public int cancelQuotes(String participant, java.util.Collection<String> symbols, CancelReason reason) {
        for (String symbol : symbols) state(symbol);
        int count = 0;
        quoting = participant;
        try {
            List<Order> working = new ArrayList<>();
            for (Long id : quoteSides.values()) {
                Order order = ordersById.get(id);
                if (order == null || !order.isWorking() || !order.participant.equals(participant)) continue;
                if (!symbols.isEmpty() && !symbols.contains(order.symbol)) continue;
                if ((reason == CancelReason.MASS_CANCEL || reason == CancelReason.RISK_LIMIT || reason == CancelReason.KILL_SWITCH)
                    && cancelCutoff(order) != null) continue; // as for cancelAll
                working.add(order);
            }
            working.sort(java.util.Comparator.comparingLong(order -> order.orderId)); // oldest first
            for (Order order : working) {
                terminate(order, reason, null);
                publishMarketData(states.get(order.symbol));
                count++;
            }
        } finally {
            quoting = null;
            settleRisk();
        }
        return count;
    }

    // ------------------------------------------------------------------ risk controls

    /**
     * The kill switch: blocks the participant's order entry (new orders and replaces are rejected,
     * cancels are not) until {@link #unblock}, and with {@code cancel} also cancels its working orders,
     * except auction-only orders past their cancel cutoff (Nasdaq Equity 6 Section 3, NYSE Rule
     * 7.19(h)). Blocking a participant already blocked only cancels, if asked. An unknown participant
     * is an error, unless participants are registered automatically (then it is registered, blocked).
     */
    public void block(String participant, boolean cancel) {
        try {
            Objects.requireNonNull(participant, "participant");
            if (!participants.containsKey(participant) && config.autoRegister() && !participant.isBlank()) {
                register(Participant.of(participant)); // blocked before its first order
            }
            known(participant);
            if (!blocked.containsKey(participant)) {
                blocked.put(participant, "KILL_SWITCH");
                emit(new Event.ParticipantBlocked(seq(), now, participant, "KILL_SWITCH", null, null));
            }
            if (cancel) cancelAllNow(participant, CancelReason.KILL_SWITCH, null, null);
        } finally {
            settleRisk();
        }
    }

    /**
     * Lifts a block (the kill switch's or a credit limit breach's: one unblock lifts either, whichever
     * the reason now is). Nothing happens if the participant is not blocked. An unknown participant is
     * an error, unless participants are registered automatically.
     */
    public void unblock(String participant) {
        try {
            if (participant != null && !participants.containsKey(participant) && config.autoRegister()) return; // never blocked
            known(participant);
            if (blocked.remove(participant) != null) emit(new Event.ParticipantUnblocked(seq(), now, participant));
        } finally {
            settleRisk();
        }
    }

    private void known(String participant) {
        Objects.requireNonNull(participant, "participant");
        if (!participants.containsKey(participant)) throw new IllegalArgumentException("unknown participant: " + participant);
    }

    /** Why the participant's order entry is blocked (CREDIT_LIMIT or KILL_SWITCH); null if it is not. */
    public String blockedReason(String participant) {
        return blocked.get(participant);
    }

    /**
     * The participant's exposure for its credit limit: the notional of its working orders (booked
     * price times leaves quantity; none for an order without a price) plus today's executions.
     */
    public BigDecimal exposure(String participant) {
        refreshExposure();
        return executedToday.getOrDefault(participant, BigDecimal.ZERO).add(openExposure.getOrDefault(participant, BigDecimal.ZERO));
    }

    /** Brings {@link #openExposure} up to date with the orders changed since: work in proportion to the changes. */
    private void refreshExposure() {
        if (exposureDirty.isEmpty()) return;
        for (Long orderId : exposureDirty) {
            Order order = ordersById.get(orderId);
            if (order == null) continue;
            BigDecimal counts = openNotional(order);
            BigDecimal counted = countedNotional.getOrDefault(orderId, BigDecimal.ZERO);
            if (counts.compareTo(counted) == 0) continue;
            openExposure.merge(order.participant, counts.subtract(counted), BigDecimal::add);
            if (counts.signum() == 0) countedNotional.remove(orderId);
            else countedNotional.put(orderId, counts);
        }
        exposureDirty.clear();
    }

    /** Notes the order an event is about, so its part of its owner's exposure is brought up to date. */
    private void noteExposure(Event event) {
        long orderId;
        if (event instanceof Event.OrderAccepted e) orderId = e.orderId();
        else if (event instanceof Event.Fill e) orderId = e.orderId();
        else if (event instanceof Event.OrderCancelled e) orderId = e.orderId();
        else if (event instanceof Event.OrderReplaced e) orderId = e.orderId();
        else if (event instanceof Event.OrderRepriced e) orderId = e.orderId();
        else if (event instanceof Event.OrderTriggered e) orderId = e.orderId();
        else if (event instanceof Event.PeakRefreshed e) orderId = e.orderId();
        else return;
        exposureDirty.add(orderId);
    }

    private static BigDecimal openNotional(Order order) {
        return order.price == null || !order.isWorking() ? BigDecimal.ZERO : order.price.multiply(BigDecimal.valueOf(order.leavesQty));
    }

    private String blockedText(String participant) {
        String reason = blocked.get(participant);
        if (reason == null) return null;
        return "Order entry is blocked for " + participant + (reason.equals("KILL_SWITCH") ? " by the kill switch"
            : ": its credit limit was breached") + "; cancels are still accepted";
    }

    /**
     * Why an order of {@code quantity} at {@code price} (null for none: valued at the last
     * last-sale eligible trade, else the reference price) is over the participant's maximum notional.
     */
    private String notionalProblem(InstrumentState state, RiskLimits risk, long quantity, BigDecimal price) {
        if (risk.maxOrderNotional() == null) return null;
        BigDecimal notional = orderNotional(state, quantity, price);
        if (notional == null || notional.compareTo(risk.maxOrderNotional()) <= 0) return null;
        return "Order notional " + notional.toPlainString() + (price == null ? " (at " + notionalValuation(state, null).toPlainString() + ")" : "")
            + " exceeds the limit of " + risk.maxOrderNotional().toPlainString();
    }

    /** An order's notional for the maximum notional check; null if there is no price to value it at. */
    private static BigDecimal orderNotional(InstrumentState state, long quantity, BigDecimal price) {
        BigDecimal valuation = notionalValuation(state, price);
        return valuation == null ? null : valuation.multiply(BigDecimal.valueOf(quantity));
    }

    private static BigDecimal notionalValuation(InstrumentState state, BigDecimal price) {
        return price != null ? price : state.last != null ? state.last : state.referencePrice;
    }

    /**
     * The price an order is valued at for the credit check, on entry or replace: where it would be
     * booked (its limit, moved inside a Limit Up-Limit Down band or above the bid under the short sale
     * price test; a midpoint peg where it would be pegged, else its limit), or for a sell that meets
     * the book at once ({@code tradesNow}) the best bid if that is higher, since it would trade there.
     * Null for a market order.
     */
    private BigDecimal creditPrice(InstrumentState state, Side side, OrderType type, ShortSale shortSale, boolean tradesNow,
                                   BigDecimal limit) {
        if (type == OrderType.MIDPOINT_PEG) {
            BigDecimal pegged = pegPrice(state, side, limit);
            return pegged != null ? pegged : limit;
        }
        if (limit == null) return null;
        BigDecimal booked = workingPrice(state, side, shortSale, limit, null);
        if (side != Side.SELL || !tradesNow) return booked;
        BigDecimal bid = state.book.bestPrice(Side.BUY);
        return bid != null && bid.compareTo(booked) > 0 ? bid : booked;
    }

    /**
     * Why an order would take the participant over its credit limit: its exposure, less
     * {@code before} (what the order already counts for, if it is being replaced), plus {@code after}.
     */
    private String creditProblem(String participant, RiskLimits risk, BigDecimal before, BigDecimal after) {
        if (risk.creditLimit() == null) return null;
        BigDecimal exposure = exposure(participant);
        BigDecimal total = exposure.subtract(before).add(after);
        if (total.compareTo(risk.creditLimit()) <= 0) return null;
        return "Exposure " + total.toPlainString() + " (open orders and today's executions " + exposure.toPlainString()
            + (before.signum() == 0 ? "" : ", less " + before.toPlainString()) + ", plus " + after.toPlainString()
            + ") would exceed the credit limit of " + risk.creditLimit().toPlainString();
    }

    /**
     * Counts the order in the participant's run of duplicates on its side and says why it is one too
     * many; null if it is not. Orders this check rejects count too (NYSE Rule 7.19).
     */
    private String duplicateProblem(String participant, RiskLimits risk, NewOrder request, BigDecimal price, BigDecimal stop) {
        if (risk.maxDuplicates() == 0) return null;
        String key = participant + "\u0000" + request.side();
        DuplicateRun run = duplicateRuns.get(key);
        // Times are of one day (the runs are cleared at the next), so no wrapping past midnight.
        boolean same = run != null && run.symbol.equals(request.symbol()) && run.type == request.orderType()
            && Objects.equals(run.price, price) && Objects.equals(run.stop, stop) && run.quantity == request.quantity()
            && Duration.between(run.at, now).compareTo(risk.duplicateWindow()) <= 0;
        if (same) {
            run.count++;
            run.at = now;
        } else {
            duplicateRuns.put(key, new DuplicateRun(request.symbol(), request.orderType(), price, stop, request.quantity(), now));
            return null;
        }
        if (run.count <= risk.maxDuplicates()) return null;
        return "Duplicate " + run.count + " in a row (same symbol, side, order type, prices and quantity within "
            + length(risk.duplicateWindow()) + "): at most " + risk.maxDuplicates() + " allowed";
    }

    private static final class DuplicateRun {
        final String symbol;
        final OrderType type;
        final BigDecimal price;
        final BigDecimal stop;
        final long quantity;
        LocalTime at;
        int count;

        DuplicateRun(String symbol, OrderType type, BigDecimal price, BigDecimal stop, long quantity, LocalTime at) {
            this.symbol = symbol;
            this.type = type;
            this.price = price;
            this.stop = stop;
            this.quantity = quantity;
            this.at = at;
        }
    }

    /**
     * After every command: blocks each participant whose exposure is over its credit limit (an
     * execution of a market order, or an order re-priced, can take it there), and cancels its orders
     * if its settings say so. Runs at the end of each public operation, never in the middle of matching.
     */
    private void settleRisk() {
        if (settlingRisk) return;
        settlingRisk = true;
        try {
            boolean again = true;
            while (again) {
                again = settleQuoteProtection(); // its withdrawals, too, may move pegs into trades
                for (Participant participant : participants.values()) {
                    RiskLimits risk = participant.risk();
                    if (risk.creditLimit() == null || "CREDIT_LIMIT".equals(blocked.get(participant.id()))) continue;
                    BigDecimal exposure = exposure(participant.id());
                    if (exposure.compareTo(risk.creditLimit()) <= 0) continue;
                    // A kill switch block that is now a breach too is reported again, with the new reason.
                    blocked.put(participant.id(), "CREDIT_LIMIT");
                    emit(new Event.ParticipantBlocked(seq(), now, participant.id(), "CREDIT_LIMIT", exposure, risk.creditLimit()));
                    if (risk.cancelOnBreach() && cancelAllNow(participant.id(), CancelReason.RISK_LIMIT, null, null) > 0) {
                        again = true; // the cancels may have moved pegs into trades
                    }
                }
            }
        } finally {
            settlingRisk = false;
        }
    }

    /** Fault injection: reject the participant's next {@code count} new orders with code {@code INJECTED}. */
    public void injectRejects(String participant, int count, String text) {
        if (count <= 0) {
            injectedRejects.remove(participant);
            return;
        }
        injectedRejects.put(participant, new InjectedRejects(count, text == null ? "Rejected by fault injection" : text));
    }

    /** For tests: checks internal book bookkeeping; throws IllegalStateException if it is inconsistent. */
    void verifyBooks() {
        refreshExposure();
        Map<String, BigDecimal> recomputed = new HashMap<>();
        for (Order order : ordersById.values()) {
            BigDecimal notional = openNotional(order);
            if (notional.signum() != 0) recomputed.merge(order.participant, notional, BigDecimal::add);
        }
        for (String participant : participants.keySet()) {
            BigDecimal kept = openExposure.getOrDefault(participant, BigDecimal.ZERO);
            BigDecimal actual = recomputed.getOrDefault(participant, BigDecimal.ZERO);
            if (kept.compareTo(actual) != 0) {
                throw new IllegalStateException("open exposure of " + participant + " is kept as " + kept + " but is " + actual);
            }
        }
        for (InstrumentState state : states.values()) {
            state.book.verifyTotals();
            BigDecimal bid = state.book.bestPrice(Side.BUY);
            BigDecimal ask = state.book.bestPrice(Side.SELL);
            if (state.phase.isContinuous() && bid != null && ask != null && bid.compareTo(ask) >= 0) {
                throw new IllegalStateException(state.instrument.symbol() + " is crossed, hidden orders included: " + bid + " / " + ask);
            }
        }
    }

    // ------------------------------------------------------------------ queries

    public LocalTime now() {
        return now;
    }

    public VenueConfig config() {
        return config;
    }

    /** The auction a running volatility interruption extends (VOLATILITY for continuous trading); null if none. */
    public AuctionType interruptedAuction(String symbol) {
        return state(symbol).interrupted;
    }

    /** When the instrument's volatility interruption ends; null if there is none or it is extended. */
    public LocalTime interruptionEnds(String symbol) {
        return state(symbol).interruptionEnds;
    }

    public Phase phase(String symbol) {
        return state(symbol).phase;
    }

    public BigDecimal referencePrice(String symbol) {
        return state(symbol).referencePrice;
    }

    public List<String> symbols() {
        return List.copyOf(states.keySet());
    }

    public List<String> participantIds() {
        return List.copyOf(participants.keySet());
    }

    public OrderView order(String participant, String clOrdId) {
        Order order = find(participant, clOrdId);
        return order == null ? null : view(order);
    }

    public OrderView order(long orderId) {
        Order order = ordersById.get(orderId);
        return order == null ? null : view(order);
    }

    public List<OrderView> orders() {
        List<OrderView> out = new ArrayList<>();
        for (Order order : ordersById.values()) out.add(view(order));
        return out;
    }

    public List<BookLevel> depth(String symbol, Side side) {
        return state(symbol).book.depth(side);
    }

    /** Displayed resting orders of a side in priority order, for order-by-order market data. */
    public List<BookOrder> displayedOrders(String symbol, Side side) {
        return state(symbol).book.displayedOrders(side);
    }

    /** Quantity of resting market orders (call phases only). */
    public long marketQuantity(String symbol, Side side) {
        return state(symbol).book.marketQuantity(side);
    }

    public Map<String, Long> positions(String participant) {
        Map<String, Long> held = positions.get(participant);
        return held == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(held));
    }

    /** Net positions of all participants that have one. */
    public Map<String, Map<String, Long>> allPositions() {
        Map<String, Map<String, Long>> out = new TreeMap<>();
        positions.forEach((participant, held) -> {
            TreeMap<String, Long> nonZero = new TreeMap<>();
            held.forEach((symbol, qty) -> { if (qty != 0) nonZero.put(symbol, qty); });
            if (!nonZero.isEmpty()) out.put(participant, nonZero);
        });
        return out;
    }

    /** The quote last published (the round-lot best bid and offer); null before the first. */
    public Event.BookTop quote(String symbol) {
        return state(symbol).lastTop;
    }

    public Event.AuctionCompleted lastAuction(String symbol) {
        return state(symbol).lastAuction;
    }

    public Event.AuctionIndication lastIndication(String symbol) {
        return state(symbol).lastIndication;
    }

    public InstrumentStats stats(String symbol) {
        InstrumentState state = state(symbol);
        BigDecimal vwap = state.volume == 0 ? null
            : state.notional.divide(BigDecimal.valueOf(state.volume), state.instrument.priceScale() + 4, RoundingMode.HALF_EVEN)
                .stripTrailingZeros();
        return new InstrumentStats(symbol, state.openPrice, state.closePrice, state.high, state.low, state.last,
            state.volume, state.trades, vwap);
    }

    public List<Event> events() {
        return Collections.unmodifiableList(events);
    }

    /** Events with a sequence number greater than {@code seq}. */
    public List<Event> eventsAfter(long seq) {
        int from = (int) Math.max(0, Math.min(seq, events.size()));
        return Collections.unmodifiableList(new ArrayList<>(events.subList(from, events.size())));
    }

    public long lastSeq() {
        return nextSeq - 1;
    }

    // ------------------------------------------------------------------ phases and auctions

    private void openMarket() {
        for (InstrumentState state : states.values()) {
            if (state.halted) continue;
            // After the pre-market session the opening cross gathers the orders held for regular hours.
            if (state.phase == Phase.PRE_MARKET) changePhase(state, Phase.OPENING_CALL);
            if (auction(state, AuctionType.OPENING)) changePhase(state, Phase.CONTINUOUS);
            publishMarketData(state);
            triggerStops(state);
        }
    }

    private void startClosingCall() {
        if (marketHalt == 1 || marketHalt == 2) clearMarketHalt();
        for (InstrumentState state : states.values()) {
            for (Order order : new ArrayList<>(state.held.values())) {
                order.held = false;
                state.book.add(order);
            }
            state.held.clear();
            // A volatility interruption still running gives way to the closing auction (T7 Xetra 9.2.1).
            // If it was extending the opening auction, that auction never happens: its at-the-open
            // orders end as they would have after it.
            if (state.interrupted == AuctionType.OPENING) {
                for (Order order : state.book.allOrders(Side.BUY)) cancelAtTheOpen(order);
                for (Order order : state.book.allOrders(Side.SELL)) cancelAtTheOpen(order);
            }
            state.interruptionEnds = null;
            state.interrupted = null;
            state.luldPause = false;
            state.pauseBand = null;
            if (!state.halted) changePhase(state, Phase.CLOSING_CALL);
            publishMarketData(state);
        }
    }

    private void closeMarket() {
        for (InstrumentState state : states.values()) {
            state.halted = false;
            if (marketHalt == 3) {
                // No instrument trades again after a Level 3 halt: no closing auction and no post-market
                // session, and the last trade of the day is the closing price for tomorrow's reference.
                state.marketHalted = false;
                state.resumeAuction = null;
                finishClose(state, Phase.CLOSED);
                continue;
            }
            if (state.phase != Phase.CLOSING_CALL) changePhase(state, Phase.CLOSING_CALL);
            if (auction(state, AuctionType.CLOSING)) finishClose(state);
            else publishMarketData(state); // closes when the volatility interruption ends
        }
    }

    private void finishClose(InstrumentState state) {
        finishClose(state, schedulePhase == Phase.POST_MARKET ? Phase.POST_MARKET : Phase.CLOSED);
    }

    /**
     * After the closing auction: what remains of auction orders ends, and today's orders expire,
     * except extended-hours ones when a post-market session follows ({@code next}).
     */
    private void finishClose(InstrumentState state, Phase next) {
        for (Order order : new ArrayList<>(ordersById.values())) {
            if (!order.symbol.equals(state.instrument.symbol()) || !order.isWorking()) continue;
            if ((order.isMarket() && !order.waiting) || order.tif == TimeInForce.AT_THE_CLOSE) {
                terminate(order, CancelReason.AUCTION_REMAINDER, null);
            } else if (expiresToday(order) && !(next == Phase.POST_MARKET && order.extendedHours)) {
                // GTD orders with an expire time expire at that time, even after the close.
                terminate(order, CancelReason.EXPIRED, null);
            }
        }
        changePhase(state, next);
        state.tradePrices.clear(); // nothing triggers after the close, not even the closing auction's trades
        publishMarketData(state);
    }

    /** A DAY order, or a GTD order good for the end of today's session: it expires when the session ends. */
    private boolean expiresToday(Order order) {
        return order.tif == TimeInForce.GTD ? order.expireDay == day && order.expireAt == null : order.tif != TimeInForce.GTC;
    }

    /**
     * The pre-market session starts: each instrument trades continuously, for extended-hours orders.
     * Orders for regular hours wait off the book until the opening auction.
     */
    private void startPreMarket() {
        for (InstrumentState state : states.values()) {
            changePhase(state, Phase.PRE_MARKET);
            if (crossed(state)) {
                // Extended-hours orders crossed while a Level 3 halt stopped all trading meet first.
                uncross(state, AuctionType.REOPENING);
            }
            publishMarketData(state);
        }
    }

    /** The post-market session ends: extended-hours orders for today expire, and the market closes. */
    private void endPostMarket() {
        for (InstrumentState state : states.values()) {
            if (state.phase != Phase.POST_MARKET) continue; // already closed, or a closing interruption still running
            for (Order order : new ArrayList<>(ordersById.values())) {
                if (order.symbol.equals(state.instrument.symbol()) && order.isWorking() && expiresToday(order)) {
                    terminate(order, CancelReason.EXPIRED, null);
                }
            }
            changePhase(state, Phase.CLOSED);
            state.tradePrices.clear();
            publishMarketData(state);
        }
    }

    // ------------------------------------------------------------------ volatility interruptions

    /** A potential price outside one of the instrument's price ranges. */
    private record Breach(BigDecimal price, String range, BigDecimal reference, BigDecimal lower, BigDecimal upper) {
    }

    /**
     * The first price range {@code price} lies outside: the dynamic range around
     * {@code dynamicReference} (skipped when null), then the static range around the last auction
     * price. Null when the price is inside both, or the instrument has no ranges.
     */
    private Breach breach(InstrumentState state, BigDecimal price, BigDecimal dynamicReference) {
        // Price ranges (and their interruptions) are for regular hours: none in extended hours.
        if (price == null || state.phase.isExtended()) return null;
        Breach dynamic = outside(price, "DYNAMIC", dynamicReference, state.instrument.dynamicRangePercent());
        return dynamic != null ? dynamic : outside(price, "STATIC", state.staticReference, state.instrument.staticRangePercent());
    }

    private static Breach outside(BigDecimal price, String range, BigDecimal reference, BigDecimal percent) {
        if (reference == null || percent == null) return null;
        BigDecimal hundred = BigDecimal.valueOf(100);
        BigDecimal lower = reference.multiply(hundred.subtract(percent)).movePointLeft(2).stripTrailingZeros();
        BigDecimal upper = reference.multiply(hundred.add(percent)).movePointLeft(2).stripTrailingZeros();
        if (price.compareTo(lower) >= 0 && price.compareTo(upper) <= 0) return null;
        // Plain scale (no exponent), e.g. 49 rather than 4.9E+1, for events and JSON.
        return new Breach(price, range, reference, new BigDecimal(lower.toPlainString()), new BigDecimal(upper.toPlainString()));
    }

    /**
     * Runs a scheduled (or re-opening) auction, unless its price would leave a price range: then a
     * volatility interruption extends the call phase instead (T7 Xetra 9.2.2). Returns whether the
     * auction took place.
     */
    private boolean auction(InstrumentState state, AuctionType type) {
        if (state.instrument.hasPriceRanges()) {
            AuctionClearing.Result result = AuctionClearing.determine(state.book.aggregatedInterest(Side.BUY),
                state.book.aggregatedInterest(Side.SELL), state.referencePrice, state.instrument.grid());
            BigDecimal price = result.price() == null ? null : state.instrument.normalise(result.price());
            Breach breach = breach(state, price, state.referencePrice);
            if (breach != null) {
                interrupt(state, type, breach);
                return false;
            }
        }
        uncross(state, type);
        return true;
    }

    private void interrupt(InstrumentState state, AuctionType type, Breach breach) {
        interrupt(state, type, breach, state.instrument.interruptionLength());
    }

    /** Starts the volatility interruption a breach calls for: none when matching stopped at a Limit Up-Limit Down band. */
    private void interruptFor(InstrumentState state, Breach breach) {
        if (breach != null && breach != BAND_STOP) interrupt(state, AuctionType.VOLATILITY, breach);
    }

    private void interrupt(InstrumentState state, AuctionType type, Breach breach, Duration length) {
        long endNanos = now.toNanoOfDay() + length.toNanos();
        // The venue runs one day: an interruption reaching past midnight lasts until the end of it.
        state.interruptionEnds = endNanos > LocalTime.MAX.toNanoOfDay() ? LocalTime.MAX : LocalTime.ofNanoOfDay(endNanos);
        state.interrupted = type;
        emit(new Event.VolatilityInterruption(seq(), now, state.instrument.symbol(), type, breach.price(), breach.range(),
            breach.reference(), breach.lower(), breach.upper(), state.interruptionEnds));
        changePhase(state, Phase.VOLATILITY_INTERRUPTION);
        publishMarketData(state);
    }

    /**
     * End of the interruption's call phase: the price determination takes place if its price lies
     * in the static range; otherwise the interruption is extended until {@link #resume}.
     */
    private void endInterruption(InstrumentState state) {
        AuctionClearing.Result result = AuctionClearing.determine(state.book.aggregatedInterest(Side.BUY),
            state.book.aggregatedInterest(Side.SELL), state.referencePrice, state.instrument.grid());
        BigDecimal price = result.price() == null ? null : state.instrument.normalise(result.price());
        if (state.luldPause) {
            LocalTime extended = pauseEnd();
            if (price != null && extended != null
                && (price.compareTo(state.collarLower) < 0 || price.compareTo(state.collarUpper) > 0)) {
                // Outside the collars: five more minutes, with the collar on that side wider (Nasdaq 4120(c)(10)).
                BigDecimal step = collarStep(state.pauseBand);
                if (price.compareTo(state.collarLower) < 0) state.collarLower = atLeastFirstTick(state, state.collarLower.subtract(step));
                else state.collarUpper = state.instrument.roundToTick(state.collarUpper.add(step));
                state.interruptionEnds = extended;
                emit(new Event.VolatilityInterruption(seq(), now, state.instrument.symbol(), state.interrupted, price, "LULD",
                    state.pauseBand, state.collarLower, state.collarUpper, extended));
                publishMarketData(state);
                return;
            }
            finishInterruption(state);
            return;
        }
        Breach breach = breach(state, price, null);
        if (breach != null) {
            state.interruptionEnds = null;
            emit(new Event.VolatilityInterruption(seq(), now, state.instrument.symbol(), state.interrupted, breach.price(),
                breach.range(), breach.reference(), breach.lower(), breach.upper(), null));
            publishMarketData(state);
            return;
        }
        finishInterruption(state);
    }

    private void finishInterruption(InstrumentState state) {
        AuctionType type = state.interrupted;
        state.luldPause = false;
        state.interrupted = null;
        state.interruptionEnds = null;
        uncross(state, type);
        if (type == AuctionType.CLOSING) {
            finishClose(state);
            return;
        }
        changePhase(state, Phase.CONTINUOUS);
        publishMarketData(state);
        triggerStops(state);
    }

    private void uncross(InstrumentState state, AuctionType type) {
        List<Order> buys = state.book.allOrders(Side.BUY);
        List<Order> sells = state.book.allOrders(Side.SELL);
        AuctionClearing.Result result = AuctionClearing.determine(interests(buys), interests(sells),
            state.referencePrice, state.instrument.grid());
        BigDecimal price = result.price() == null ? null : state.instrument.normalise(result.price());
        Event.AuctionCompleted completed = new Event.AuctionCompleted(seq(), now, state.instrument.symbol(), type, price,
            result.volume(), result.surplus(), result.surplusSide(), state.referencePrice, result.rule(),
            result.explanation(), result.candidates());
        state.lastAuction = completed;
        state.lastIndication = null;
        // A cross in an extended-hours session (after a Level 3 halt) sets no reference, like its trades;
        // nor does one of less than a round lot (the LULD reference is then the one before, as at Cboe).
        boolean extended = state.phase.isExtended();
        state.uncrossPrice = extended || result.volume() < state.instrument.roundLot() ? null : price;
        emit(completed);
        if (price != null) {
            List<Order> eligibleBuys = new ArrayList<>();
            for (Order buy : buys) if (buy.isMarket() || buy.price.compareTo(price) >= 0) eligibleBuys.add(buy);
            List<Order> eligibleSells = new ArrayList<>();
            for (Order sell : sells) if (sell.isMarket() || sell.price.compareTo(price) <= 0) eligibleSells.add(sell);
            int b = 0;
            int s = 0;
            long executed = 0;
            state.auctionVolume = result.volume(); // the auction is one print: an odd lot only if all of it is
            try {
                while (b < eligibleBuys.size() && s < eligibleSells.size()) {
                    Order buy = eligibleBuys.get(b);
                    Order sell = eligibleSells.get(s);
                    long qty = Math.min(buy.leavesQty, sell.leavesQty);
                    trade(state, buy, sell, price, qty, null, type);
                    executed += qty;
                    if (buy.leavesQty == 0) b++;
                    if (sell.leavesQty == 0) s++;
                }
            } finally {
                state.auctionVolume = 0;
            }
            if (executed != result.volume()) {
                throw new IllegalStateException("auction allocated " + executed + " but determined " + result.volume());
            }
            // Auctions execute icebergs' full quantity; whatever is left shows a fresh peak and keeps its priority.
            List<Order> both = new ArrayList<>(buys);
            both.addAll(sells);
            for (Order order : both) {
                if (!order.isIceberg() || !order.isWorking() || !state.book.contains(order)) continue;
                state.book.remove(order);
                order.showPeak();
                state.book.add(order);
            }
            // An auction of less than a round lot sets no official price (NYSE Rule 123C, Cboe Rule
            // 11.23): the close is then the last last-sale eligible trade.
            boolean roundLot = result.volume() >= state.instrument.roundLot();
            if (!extended && roundLot) state.staticReference = price;
            if (type == AuctionType.OPENING && roundLot) state.openPrice = price;
            if (type == AuctionType.CLOSING && roundLot) state.closePrice = price;
        }
        if (type != AuctionType.CLOSING) {
            for (Order order : state.book.allOrders(Side.BUY)) cancelAuctionOnly(order, type);
            for (Order order : state.book.allOrders(Side.SELL)) cancelAuctionOnly(order, type);
        }
    }

    private void cancelAtTheOpen(Order order) {
        if (order.tif == TimeInForce.AT_THE_OPEN) terminate(order, CancelReason.AUCTION_REMAINDER, null);
    }

    private void cancelAuctionOnly(Order order, AuctionType type) {
        if (order.isMarket() || (type == AuctionType.OPENING && order.tif == TimeInForce.AT_THE_OPEN)) {
            terminate(order, CancelReason.AUCTION_REMAINDER, null);
        }
    }

    private static List<AuctionClearing.Interest> interests(List<Order> orders) {
        List<AuctionClearing.Interest> out = new ArrayList<>(orders.size());
        for (Order order : orders) out.add(new AuctionClearing.Interest(order.isMarket() ? null : order.price, order.leavesQty));
        return out;
    }

    /** Whether the order's open quantity is held against the seller's position (a long sale under position checks). */
    private boolean reserves(Order order) {
        return order.side == Side.SELL && order.shortSale == null && participants.get(order.participant).positionCheck();
    }

    private boolean restricted(InstrumentState state) {
        return state.shortSaleTestThrough >= day;
    }

    /**
     * US Regulation SHO Rule 201: a trade at least 10% below the previous close starts the short
     * sale price test for the rest of the day and the next trading day.
     */
    private void checkShortSaleTrigger(InstrumentState state, BigDecimal price) {
        if (state.previousClose == null || state.shortSaleTestThrough > day || state.triggeredAt != null) return;
        if (price.compareTo(state.previousClose.multiply(new BigDecimal("0.9"))) > 0) return;
        // Started once the order or auction that traded is done (at the next market data update), so
        // it never changes the book in the middle of matching or an uncross.
        state.triggeredAt = price;
    }

    private void startShortSaleTest(InstrumentState state, BigDecimal price) {
        state.shortSaleTestThrough = day + 1;
        emit(new Event.ShortSaleRestricted(seq(), now, state.instrument.symbol(), price,
            price == null ? null : state.previousClose, state.shortSaleTestThrough));
        // A market short sale waiting for an auction (in the book, or held for the close) has no price to keep above the bid.
        List<Order> waiting = new ArrayList<>(state.book.marketOrders(Side.SELL));
        waiting.addAll(state.held.values());
        for (Order order : waiting) {
            if (order.shortSale == ShortSale.SHORT && order.isMarket() && order.isWorking()) {
                terminate(order, CancelReason.SHORT_SALE_PRICE_TEST, null);
            }
        }
        // A midpoint peg follows the midpoint, not the bid: a short one is not kept under the test.
        for (Order peg : new ArrayList<>(state.pegs.values())) {
            if (peg.shortSale == ShortSale.SHORT && peg.isWorking()) terminate(peg, CancelReason.SHORT_SALE_PRICE_TEST, null);
        }
    }

    /**
     * The price test no longer applies: re-priced short sales go back to their own limit. In
     * continuous trading one whose limit reaches the bid trades, as an amend to that price would.
     */
    private void restoreShortSales(InstrumentState state) {
        if (restricted(state)) return;
        // One held off the book (a regular-hours order during an extended-hours session) goes back off the book.
        for (Order order : new ArrayList<>(state.held.values())) {
            if (order.ownLimit == null || !order.isWorking()) continue;
            state.held.remove(order.prioritySeq);
            BigDecimal old = order.price;
            BigDecimal limit = order.ownLimit;
            order.price = limit;
            order.ownLimit = null;
            order.prioritySeq = priority(order);
            order.showPeak();
            state.held.put(order.prioritySeq, order);
            emit(new Event.OrderRepriced(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                order.side, old, limit, limit));
        }
        boolean traded = false;
        for (Order order : state.book.limitOrders(Side.SELL)) {
            if (order.ownLimit == null || !order.isWorking() || !state.book.contains(order)) continue;
            BigDecimal old = order.price;
            BigDecimal limit = order.ownLimit;
            state.book.remove(order);
            order.price = limit;
            order.ownLimit = null;
            order.prioritySeq = priority(order);
            order.showPeak();
            emit(new Event.OrderRepriced(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                order.side, old, limit, limit));
            Breach breach = null;
            if (state.phase.isContinuous()) {
                long before = order.leavesQty;
                breach = matchAggressor(state, order);
                traded |= order.leavesQty != before;
                order.showPeak();
            }
            if (order.isWorking()) state.book.add(order);
            if (order.isWorking()) interruptFor(state, breach);
        }
        if (traded) triggerStops(state);
    }

    /**
     * The lowest price a short sale may rest at under the price test: the first tick above the
     * quoted bid (Rule 201 is about the national best bid: displayed, and a round lot); null if there
     * is none. Hidden bids and odd lots above it are not a floor: a short sale may trade with them,
     * above the best bid (and a floor at a hidden bid would show where it is).
     */
    private BigDecimal shortSaleFloor(InstrumentState state) {
        BigDecimal bid = state.phase.isContinuous() ? quotePrice(state, Side.BUY)
            : state.phase.isCall() ? state.lastContinuousBid : null;
        if (bid == null) return null;
        BigDecimal floor = state.instrument.tickAbove(bid);
        if (restricted(state)) state.lastShortFloor = floor;
        return floor;
    }

    /** The operator starts the short sale price test, as the listing market would: today and the next trading day. */
    public void restrictShortSales(String symbol) {
        try {
            restrictShortSalesNow(symbol);
        } finally {
            settleRisk();
        }
    }

    private void restrictShortSalesNow(String symbol) {
        InstrumentState state = state(symbol);
        startShortSaleTest(state, null);
        publishMarketData(state);
    }

    /** Whether the short sale price test applies to the symbol today. */
    public boolean shortSalesRestricted(String symbol) {
        return restricted(state(symbol));
    }

    /**
     * Where a limit order on {@code order}'s side with limit {@code limit} works now: inside the
     * Limit Up-Limit Down bands in continuous trading (a buy at most the upper band, a sell at least
     * the lower one), and for a short sale (not exempt) under the price test above the best bid.
     * With no bid to keep above, a short sale the test held stays where it is: at {@code current},
     * up to the last floor (null for an order arriving: its own limit). One held only by a band
     * still follows the band.
     */
    private BigDecimal workingPrice(InstrumentState state, Order order, BigDecimal limit, BigDecimal current) {
        return workingPrice(state, order.side, order.shortSale, limit, current);
    }

    private BigDecimal workingPrice(InstrumentState state, Side side, ShortSale shortSale, BigDecimal limit, BigDecimal current) {
        boolean bands = bandsActive(state);
        if (side == Side.BUY) return bands ? limit.min(state.upperBand) : limit;
        BigDecimal price = bands ? limit.max(state.lowerBand) : limit;
        if (shortSale == ShortSale.SHORT && restricted(state)) {
            BigDecimal floor = shortSaleFloor(state);
            BigDecimal least = floor != null ? floor
                : current != null && state.lastShortFloor != null ? current.min(state.lastShortFloor) : null;
            if (least != null) price = price.max(least);
        }
        return price;
    }

    /**
     * Keeps every resting limit order where {@link #workingPrice} says. Under the short sale price
     * test, short sales (not exempt) rest above the best bid, as at Nasdaq: priced at or below it,
     * an order rests one tick above; when the bid falls, it follows down to its own limit. With no
     * bid at all, they stay where they are. In a call phase the bid is the last one of continuous
     * trading, so short sales cannot trade at or below it in the auction. When the test no longer
     * applies, orders go back to their own limit. Orders priced through a Limit Up-Limit Down band
     * rest at it and follow it towards their own limit when it moves; outside continuous trading
     * there are no bands, so they work at their own limit. A post-only order does not move back to
     * a price where it would trade. Each move is a new price, so a new place in the queue.
     */
    private boolean repriceToLimits(InstrumentState state) {
        if (state.repricing || !restricted(state) && (state.instrument.luldTier() == null || !state.limitsDirty)) return false;
        state.limitsDirty = false;
        List<Order> moves = new ArrayList<>();
        List<BigDecimal> targets = new ArrayList<>();
        for (Side side : Side.values()) {
            BigDecimal contra = state.book.bestPrice(side.opposite());
            for (Order order : state.book.limitOrders(side)) {
                if (order.isPeg()) continue;
                BigDecimal limit = order.ownLimit != null ? order.ownLimit : order.price;
                BigDecimal target = workingPrice(state, order, limit, order.price);
                if (target.compareTo(order.price) == 0) continue;
                if (order.postOnly && contra != null && crosses(side, target, contra)) {
                    state.limitsDirty = true; // to move once the other side is gone
                    continue;
                }
                moves.add(order);
                targets.add(target);
            }
        }
        if (moves.isEmpty()) return false;
        state.repricing = true;
        try {
            for (int i = 0; i < moves.size(); i++) {
                Order order = moves.get(i);
                BigDecimal target = targets.get(i);
                BigDecimal limit = order.ownLimit != null ? order.ownLimit : order.price;
                BigDecimal old = order.price;
                state.book.remove(order);
                order.price = target;
                order.ownLimit = target.compareTo(limit) == 0 ? null : limit;
                order.prioritySeq = priority(order);
                order.showPeak();
                state.book.add(order);
                emit(new Event.OrderRepriced(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol,
                    order.side, old, target, limit));
            }
            // A move can reach orders on the other side: hidden bids or odd lots above the quoted bid for
            // a short sale moved down, the offer for a buy moved up with the band. It trades with them, as
            // a new order at that price would, once midpoint pegs have followed the new quotes; if it
            // crosses displayed odd lots, pegs wait until it has traded with them.
            state.movedOrders.addAll(moves);
        } finally {
            state.repricing = false;
        }
        return true;
    }

    /**
     * Lets orders moved by {@link #repriceToLimits} trade with what they now reach (a new price is
     * a new order), after pegs have moved to the new midpoint, so none trades with a peg at a
     * midpoint that no longer holds. Returns whether anything traded.
     */
    private boolean matchMovedOrders(InstrumentState state) {
        if (state.movedOrders.isEmpty()) return false;
        List<Order> moved = new ArrayList<>(state.movedOrders);
        state.movedOrders.clear();
        boolean traded = false;
        for (Order order : moved) {
            if (!state.phase.isContinuous()) break; // an interruption stopped continuous trading
            if (!order.isWorking() || !state.book.contains(order)) continue;
            state.book.remove(order);
            long before = order.leavesQty;
            Breach breach = matchAggressor(state, order);
            traded |= order.leavesQty != before;
            if (order.isWorking()) {
                order.showPeak(); // a partly filled iceberg rests with a fresh peak
                state.book.add(order);
            }
            if (order.isWorking()) interruptFor(state, breach);
        }
        if (traded) triggerStops(state);
        return traded;
    }

    // ------------------------------------------------------------------ Limit Up-Limit Down

    private static final BigDecimal THREE = new BigDecimal("3");
    private static final BigDecimal FIFTEEN_CENTS = new BigDecimal("0.15");
    private static final long PAUSE_SECONDS = 300;
    /** Matching stopped because the next price is outside a Limit Up-Limit Down band. */
    private static final Breach BAND_STOP = new Breach(null, "LULD", null, null, null);
    /** Matching stopped because the next price is beyond a market order's collar. */
    private static final Breach COLLAR_STOP = new Breach(null, "COLLAR", null, null, null);

    /** {@code time} plus {@code seconds}; null if that is past midnight (the venue runs one day). */
    private static LocalTime later(LocalTime time, long seconds) {
        long nanos = time.toNanoOfDay() + seconds * 1_000_000_000L;
        return nanos > LocalTime.MAX.toNanoOfDay() ? null : LocalTime.ofNanoOfDay(nanos);
    }

    /** Whether the bands apply now: in continuous trading, once there is a reference price. */
    private static boolean bandsActive(InstrumentState state) {
        return state.phase == Phase.CONTINUOUS && state.lowerBand != null;
    }

    /** The lowest price of the instrument: its first tick. */
    private static BigDecimal atLeastFirstTick(InstrumentState state, BigDecimal price) {
        BigDecimal first = state.instrument.tickAbove(BigDecimal.ZERO);
        return price.compareTo(first) <= 0 ? first : state.instrument.roundToTick(price).max(first);
    }

    /** The price that decides the band percentage: the previous close (Amendment 18), else the reference. */
    private static BigDecimal bandBasis(InstrumentState state, BigDecimal reference) {
        return state.previousClose != null ? state.previousClose : reference;
    }

    /** Start of the last 25 minutes before the closing call (3:35 to 4:00 p.m. on a US day). */
    private LocalTime doublingStart() {
        return LocalTime.ofNanoOfDay(Math.max(0, schedule().closingCall().toNanoOfDay() - Duration.ofMinutes(25).toNanos()));
    }

    /** Tier 1 bands, and Tier 2 ones at $3.00 or less, double in the last 25 minutes. */
    private static boolean doubles(InstrumentState state, BigDecimal reference) {
        return state.instrument.luldTier() == 1 || bandBasis(state, reference).compareTo(THREE) <= 0;
    }

    /**
     * Sets the reference price and the bands around it (LULD Plan Appendix A): above $3.00, 5% for
     * Tier 1 and 10% for Tier 2; from $0.75 to $3.00, 20%; below $0.75, the lesser of $0.15 and 75%;
     * doubled in the last 25 minutes where {@link #doubles}. Bands are rounded to the tick, the lower
     * one at least the first tick. Sends them when they change, or always with {@code announce}.
     * Returns whether they changed.
     */
    private boolean setBands(InstrumentState state, BigDecimal reference, boolean announce) {
        Instrument instrument = state.instrument;
        BigDecimal basis = bandBasis(state, reference);
        BigDecimal width = basis.compareTo(THREE) > 0
            ? reference.multiply(new BigDecimal(instrument.luldTier() == 1 ? "0.05" : "0.10"))
            : basis.compareTo(new BigDecimal("0.75")) >= 0 ? reference.multiply(new BigDecimal("0.20"))
            : reference.multiply(new BigDecimal("0.75")).min(FIFTEEN_CENTS);
        state.doubled = doubles(state, reference) && !now.isBefore(doublingStart());
        if (state.doubled) width = width.multiply(BigDecimal.valueOf(2));
        BigDecimal lower = atLeastFirstTick(state, reference.subtract(width));
        BigDecimal upper = instrument.roundToTick(reference.add(width));
        state.luldSetAt = now;
        state.luldPending = false;
        Event.PriceBand last = state.lastBand;
        boolean changed = last == null || last.reference().compareTo(reference) != 0
            || last.lower().compareTo(lower) != 0 || last.upper().compareTo(upper) != 0;
        state.luldReference = reference;
        state.lowerBand = lower;
        state.upperBand = upper;
        state.limitsDirty = true;
        if (state.deferBand) {
            state.bandPending = true; // sent after the phase change
        } else if (changed || announce) {
            state.lastBand = new Event.PriceBand(seq(), now, instrument.symbol(), reference, lower, upper);
            emit(state.lastBand);
        }
        return changed;
    }

    /**
     * Continuous trading starts (or starts again): the reference is the auction price just
     * determined, else the band of the limit state that paused trading, else the reference before,
     * else the previous close. With none of these the first trade sets it.
     */
    private void startBands(InstrumentState state) {
        BigDecimal auctionPrice = state.uncrossPrice;
        BigDecimal pauseBand = state.pauseBand;
        state.uncrossPrice = null;
        state.pauseBand = null;
        if (state.instrument.luldTier() == null) return;
        state.recent.clear();
        state.recentSum = BigDecimal.ZERO;
        state.limitState = LimitState.NORMAL;
        state.limitSince = null;
        state.limitBand = null;
        BigDecimal reference = auctionPrice != null ? auctionPrice : pauseBand != null ? pauseBand
            : state.luldReference != null ? state.luldReference : state.previousClose;
        if (reference == null) {
            state.luldReference = null;
            state.lowerBand = null;
            state.upperBand = null;
            return;
        }
        reference = state.instrument.normalise(reference);
        if (auctionPrice != null) {
            // The opening (or reopening) print counts in the five-minute mean (LULD Plan V(B)).
            state.recent.addLast(new TimedPrice(now, reference));
            state.recentSum = reference;
        }
        setBands(state, reference, true);
    }

    /** Mean of the last five minutes' continuous trades, rounded to the tick; null if there were none. */
    private BigDecimal recentMean(InstrumentState state) {
        long cutoff = now.toNanoOfDay() - Duration.ofMinutes(5).toNanos();
        while (!state.recent.isEmpty() && state.recent.peekFirst().time().toNanoOfDay() <= cutoff) {
            state.recentSum = state.recentSum.subtract(state.recent.pollFirst().price());
        }
        if (state.recent.isEmpty()) return null;
        BigDecimal mean = state.recentSum.divide(BigDecimal.valueOf(state.recent.size()),
            state.instrument.priceScale() + 6, RoundingMode.HALF_UP);
        return state.instrument.roundToTick(mean);
    }

    /**
     * The reference price moves to the five-minute mean once that is 1% or more away and the bands
     * are at least 30 seconds old; the bands double for the last 25 minutes. In a limit state the
     * bands stay. Returns whether they changed.
     */
    private boolean updateBands(InstrumentState state) {
        if (state.instrument.luldTier() == null || state.phase != Phase.CONTINUOUS
            || state.limitState != LimitState.NORMAL) {
            return false;
        }
        if (state.luldReference == null) {
            if (state.recent.isEmpty()) return false;
            return setBands(state, state.recent.peekFirst().price(), true); // the first trade
        }
        boolean changed = false;
        if (state.doubled != (doubles(state, state.luldReference) && !now.isBefore(doublingStart()))) {
            LocalTime setAt = state.luldSetAt;
            changed = setBands(state, state.luldReference, false);
            state.luldSetAt = setAt; // the reference itself did not change
        }
        BigDecimal mean = recentMean(state);
        BigDecimal reference = state.luldReference;
        if (mean == null || mean.subtract(reference).abs().compareTo(reference.movePointLeft(2)) < 0) {
            state.luldPending = false;
            return changed;
        }
        LocalTime allowed = later(state.luldSetAt, 30);
        if (allowed == null || now.isBefore(allowed)) {
            state.luldPending = true;
            return changed;
        }
        return setBands(state, mean, false) | changed;
    }

    /**
     * Enters or leaves a limit state: the quoted offer at the lower band, or the quoted bid at the
     * upper band. Leaving one, the reference moves to the five-minute mean at
     * once. Returns whether the bands changed.
     */
    private boolean checkLimitState(InstrumentState state) {
        if (!bandsActive(state)) return false;
        BigDecimal bid = quotePrice(state, Side.BUY);
        BigDecimal ask = quotePrice(state, Side.SELL);
        LimitState next = ask != null && ask.compareTo(state.lowerBand) == 0 ? LimitState.LIMIT_DOWN
            : bid != null && bid.compareTo(state.upperBand) == 0 ? LimitState.LIMIT_UP : LimitState.NORMAL;
        if (next == state.limitState) return false;
        state.limitState = next;
        if (next != LimitState.NORMAL) {
            state.limitSince = now;
            state.limitBand = next == LimitState.LIMIT_DOWN ? state.lowerBand : state.upperBand;
            state.luldPending = false;
            emit(new Event.LimitStateChanged(seq(), now, state.instrument.symbol(), next, state.limitBand, later(now, 15)));
            return false;
        }
        state.limitSince = null;
        state.limitBand = null;
        emit(new Event.LimitStateChanged(seq(), now, state.instrument.symbol(), LimitState.NORMAL, null, null));
        BigDecimal mean = recentMean(state);
        return mean != null && setBands(state, mean, false);
    }

    /**
     * When the instrument next needs a Limit Up-Limit Down check: the end of a limit state's 15
     * seconds, a trade leaving the five-minute window, a pending reference update becoming allowed,
     * or the bands doubling. Null if none is due.
     */
    private LocalTime luldDue(InstrumentState state) {
        if (state.instrument.luldTier() == null || state.phase != Phase.CONTINUOUS) return null;
        if (state.limitState != LimitState.NORMAL) return after(null, later(state.limitSince, 15));
        LocalTime due = null;
        if (!state.recent.isEmpty()) due = after(due, later(state.recent.peekFirst().time(), PAUSE_SECONDS));
        if (state.luldPending) due = after(due, later(state.luldSetAt, 30));
        if (state.luldReference != null && !state.doubled && doubles(state, state.luldReference)) {
            due = after(due, doublingStart());
        }
        return due;
    }

    /**
     * The earlier of {@code due} and {@code candidate}, at the earliest now: several instruments can
     * be due at one instant. Each check clears what made it due (the pause starts, the trade leaves
     * the window, the update or doubling happens), so none comes back at the same instant.
     */
    private LocalTime after(LocalTime due, LocalTime candidate) {
        if (candidate == null) return due;
        if (candidate.isBefore(now)) candidate = now;
        return due == null || candidate.isBefore(due) ? candidate : due;
    }

    /** A timed check: 15 seconds in a limit state pause trading; otherwise the bands are brought up to date. */
    private void luldCheck(InstrumentState state) {
        if (state.limitState != LimitState.NORMAL) {
            LocalTime pauseAt = later(state.limitSince, 15);
            if (pauseAt != null && !now.isBefore(pauseAt)) {
                luldPause(state);
                return;
            }
        }
        publishMarketData(state);
    }

    /**
     * A five-minute trading pause, ended by a reopening auction that must be inside the collars
     * (Nasdaq Rule 4120(c)(10)): for a limit down, from the lower band less 5% ($0.15 at $3.00 or
     * less) to the upper band; for a limit up, from the lower band to the upper band plus as much.
     */
    private void luldPause(InstrumentState state) {
        BigDecimal band = state.limitBand;
        boolean down = state.limitState == LimitState.LIMIT_DOWN;
        BigDecimal step = collarStep(band);
        state.luldPause = true;
        state.pauseBand = band;
        state.collarLower = down ? atLeastFirstTick(state, band.subtract(step)) : state.lowerBand;
        state.collarUpper = down ? state.upperBand : state.instrument.roundToTick(band.add(step));
        Breach breach = new Breach(band, "LULD", band, state.collarLower, state.collarUpper);
        LocalTime ends = pauseEnd();
        interrupt(state, AuctionType.VOLATILITY, breach,
            ends == null ? Duration.ofSeconds(PAUSE_SECONDS) : Duration.ofNanos(ends.toNanoOfDay() - now.toNanoOfDay()));
    }

    /**
     * When a pause (or extension) starting now ends: in five minutes, unless that is in the last 10
     * minutes before the closing call: then there is no reopening auction, and the pause lasts until
     * the closing call (LULD Plan VII(C), 12th Amendment: no reopening after 3:50 p.m.). Null past
     * midnight.
     */
    private LocalTime pauseEnd() {
        LocalTime closingCall = schedule().closingCall();
        LocalTime lastTen = LocalTime.ofNanoOfDay(Math.max(0, closingCall.toNanoOfDay() - Duration.ofMinutes(10).toNanos()));
        LocalTime end = later(now, PAUSE_SECONDS);
        if (now.isBefore(closingCall) && (end == null || end.isAfter(lastTen))) return closingCall;
        return end;
    }

    private static BigDecimal collarStep(BigDecimal band) {
        return band.compareTo(THREE) > 0 ? band.multiply(new BigDecimal("0.05")) : FIFTEEN_CENTS;
    }

    /** The Limit Up-Limit Down bands in effect now; null outside continuous trading or without bands. */
    public Event.PriceBand priceBand(String symbol) {
        InstrumentState state = state(symbol);
        if (!bandsActive(state)) return null;
        // Continuous trading is just starting: its bands are set, their event (seq 0 here) not sent yet.
        return state.bandPending ? new Event.PriceBand(0, now, symbol, state.luldReference, state.lowerBand, state.upperBand)
            : state.lastBand;
    }

    /** The symbol's Limit Up-Limit Down state (NORMAL without bands or outside continuous trading). */
    public LimitState limitState(String symbol) {
        return state(symbol).limitState;
    }

    /**
     * The side's best price as quoted: the round-lot quote (see {@link Instrument#roundLot}), which
     * on this single venue is the national best bid or offer. Null if there is none.
     */
    private static BigDecimal quotePrice(InstrumentState state, Side side) {
        OrderBook.Quote quote = state.book.quote(side, state.instrument.roundLot());
        return quote == null ? null : quote.price();
    }

    /**
     * Midpoint of the quoted bid and offer (the round-lot quote) for a midpoint peg on {@code side}, or its limit
     * when that is less aggressive; null when a side has no quote (or the book is locked or crossed,
     * which continuous trading never leaves it). Half a tick needs one more decimal: sub-penny
     * prices are allowed for midpoint executions (Nasdaq Rule 4703(d)).
     */
    private BigDecimal pegPrice(InstrumentState state, Side side, BigDecimal limit) {
        BigDecimal bid = quotePrice(state, Side.BUY);
        BigDecimal ask = quotePrice(state, Side.SELL);
        if (bid == null || ask == null || bid.compareTo(ask) >= 0) return null;
        BigDecimal mid = bid.add(ask).divide(BigDecimal.valueOf(2));
        Instrument instrument = state.instrument;
        if (instrument.isOnTick(mid)) {
            mid = instrument.normalise(mid);
        } else {
            // The exact midpoint: one decimal more than the tick when both quotes are in one band,
            // more when they are in bands with different ticks (0.9999 / 1.01 gives 1.00495).
            int scale = Math.max(instrument.floorToTick(mid).scale() + 1, mid.stripTrailingZeros().scale());
            mid = mid.setScale(scale, RoundingMode.UNNECESSARY);
        }
        BigDecimal price = limit == null ? mid : side == Side.BUY ? limit.min(mid) : limit.max(mid);
        // Inside the Limit Up-Limit Down bands: a quote outside them can put the midpoint there.
        if (bandsActive(state)) price = side == Side.BUY ? price.min(state.upperBand) : price.max(state.lowerBand);
        return price;
    }

    /**
     * Moves every midpoint peg to where it is pegged now, with a new time priority, then lets each
     * moved one trade as a new order would. All move first, so pegs that cross meet at the new
     * midpoint, not at a price one of them has just left; since the midpoint is inside the quoted
     * spread, a peg can only meet pegs on the other side, or odd lots priced inside the round-lot
     * quote. A peg with no midpoint leaves the book
     * until there is one again. Returns whether any peg moved.
     */
    private boolean repricePegs(InstrumentState state) {
        if (state.repegging || state.phase != Phase.CONTINUOUS || state.pegs.isEmpty()) return false;
        // An order moved with a band or by the price test crosses the displayed book (odd lots included)
        // until it has traded: pegs wait for a midpoint again, so they never take it ahead of better prices.
        BigDecimal shownBid = state.book.displayedBestPrice(Side.BUY);
        BigDecimal shownAsk = state.book.displayedBestPrice(Side.SELL);
        if (shownBid != null && shownAsk != null && shownBid.compareTo(shownAsk) >= 0) return false;
        List<Order> moved = new ArrayList<>();
        boolean traded = false;
        state.repegging = true;
        try {
            for (Order peg : new ArrayList<>(state.pegs.values())) {
                if (!peg.isWorking()) {
                    state.pegs.remove(peg.orderId);
                    continue;
                }
                BigDecimal target = pegPrice(state, peg.side, peg.pegLimit);
                boolean inBook = state.book.contains(peg);
                if (target == null ? !inBook : inBook && target.compareTo(peg.price) == 0) continue;
                BigDecimal old = peg.price;
                if (inBook) state.book.remove(peg);
                peg.price = target;
                emit(new Event.OrderRepriced(seq(), now, peg.orderId, peg.participant, peg.clOrdId, peg.symbol, peg.side,
                    old, target, peg.pegLimit));
                if (target != null) {
                    peg.prioritySeq = hiddenPriority();
                    state.book.add(peg);
                }
                moved.add(peg);
            }
            for (Order peg : moved) {
                if (state.phase != Phase.CONTINUOUS) break; // an interruption cancelled the rest
                if (!peg.isWorking() || !state.book.contains(peg)) continue;
                state.book.remove(peg);
                long before = peg.leavesQty;
                Breach breach = matchAggressor(state, peg);
                traded |= peg.leavesQty != before;
                if (peg.isWorking()) state.book.add(peg);
                if (peg.isWorking()) interruptFor(state, breach);
            }
        } finally {
            state.repegging = false;
        }
        if (traded) triggerStops(state);
        return !moved.isEmpty();
    }

    /**
     * Time priority for a midpoint peg: after every displayed order at the same price, entered
     * whenever (Nasdaq ranks displayed orders ahead of non-displayed ones at a price), then by time.
     */
    private long hiddenPriority() {
        return HIDDEN_PRIORITY + nextPriority++;
    }

    /** A new time priority: behind every displayed order at its price if the order is hidden. */
    private long priority(Order order) {
        return order.isHidden() ? hiddenPriority() : nextPriority++;
    }

    /** "the best offer 100.10", or "hidden liquidity" when the best price is a midpoint peg's (not shown). */
    private static String contraText(InstrumentState state, Side side, BigDecimal contra) {
        BigDecimal shown = state.book.displayedBestPrice(side.opposite());
        if (shown == null || shown.compareTo(contra) != 0) return "hidden liquidity";
        return "the best " + (side == Side.BUY ? "offer " : "bid ") + contra.toPlainString();
    }

    private void changePhase(InstrumentState state, Phase phase) {
        if (state.phase == phase) return;
        // The bid a call phase's short sales keep above: the one trading just left (before held orders return).
        if (state.phase.isContinuous()) state.lastContinuousBid = quotePrice(state, Side.BUY);
        // Regular-hours orders leave the book for an extended-hours session, and come back for regular hours.
        if (phase.isExtended()) holdRegularOrders(state);
        else if (phase != Phase.CLOSED) releaseHeld(state);
        state.phase = phase;
        state.limitsDirty = true; // bands apply in continuous trading only
        // The new bands are set first, so whoever sees continuous trading start sees its bands, not the
        // old ones; their event follows the phase change.
        if (phase == Phase.CONTINUOUS) {
            state.deferBand = true;
            startBands(state);
            state.deferBand = false;
        }
        emit(new Event.PhaseChanged(seq(), now, state.instrument.symbol(), phase));
        if (state.bandPending) {
            state.bandPending = false;
            state.lastBand = new Event.PriceBand(seq(), now, state.instrument.symbol(), state.luldReference,
                state.lowerBand, state.upperBand);
            emit(state.lastBand);
        }
        if (phase != Phase.CONTINUOUS && state.limitState != LimitState.NORMAL) {
            state.limitState = LimitState.NORMAL;
            state.limitSince = null;
            state.limitBand = null;
            emit(new Event.LimitStateChanged(seq(), now, state.instrument.symbol(), LimitState.NORMAL, null, null));
        }
        if (phase != Phase.CONTINUOUS) {
            for (Order peg : new ArrayList<>(state.pegs.values())) {
                if (peg.isWorking()) terminate(peg, CancelReason.PEG_OUTSIDE_CONTINUOUS, null);
            }
            state.pegs.clear();
        }
        if (phase.isCall()) {
            // Post-only orders only trade passively, and nothing traded in a call phase is passive.
            for (Side side : Side.values()) {
                for (Order order : state.book.allOrders(side)) {
                    if (order.postOnly) terminate(order, CancelReason.POST_ONLY_CALL_PHASE, null);
                }
            }
        }
    }

    /** Takes regular-hours orders off the book, keeping their priority, for an extended-hours session. */
    private void holdRegularOrders(InstrumentState state) {
        for (Side side : Side.values()) {
            for (Order order : state.book.allOrders(side)) {
                if (order.extendedHours) continue;
                state.book.remove(order);
                order.held = true;
                state.held.put(order.prioritySeq, order);
            }
        }
    }

    /** Regular hours: the orders held for them (not at-the-close ones) go back on the book, in priority order. */
    private void releaseHeld(InstrumentState state) {
        for (Order order : new ArrayList<>(state.held.values())) {
            if (order.tif == TimeInForce.AT_THE_CLOSE) continue;
            state.held.remove(order.prioritySeq);
            order.held = false;
            state.book.add(order);
        }
    }

    // ------------------------------------------------------------------ continuous matching

    /**
     * Matches an incoming order against the book. Stops, and returns the breach, when the next
     * execution price would leave a price range; the dynamic range stays centred on the last price
     * before this order until it has matched as far as it can (T7 Xetra 9.1).
     */
    private Breach matchAggressor(InstrumentState state, Order order) {
        Side contra = order.side.opposite();
        BigDecimal dynamicReference = state.referencePrice;
        boolean ranges = state.instrument.hasPriceRanges();
        boolean bands = bandsActive(state);
        while (order.leavesQty > 0) {
            TreeMap<Long, Order> level = state.book.bestLevel(contra);
            if (level == null) return null;
            BigDecimal levelPrice = state.book.bestPrice(contra);
            if (!order.isMarket() && !crosses(order.side, order.price, levelPrice)) return null;
            if (bands && (levelPrice.compareTo(state.lowerBand) < 0 || levelPrice.compareTo(state.upperBand) > 0)) {
                return BAND_STOP;
            }
            if (ranges) {
                Breach breach = breach(state, levelPrice, dynamicReference);
                if (breach != null) return breach;
            }
            // The collar is the order's own limit, checked last: a band or range it reaches first decides.
            if (order.collar != null && !crosses(order.side, order.collar, levelPrice)) return COLLAR_STOP;
            Order resting = level.firstEntry().getValue();
            if (order.stpMode != StpMode.NONE && resting.stpGroup.equals(order.stpGroup)) {
                switch (order.stpMode) {
                    case CANCEL_TAKER -> {
                        terminate(order, CancelReason.SELF_TRADE, null);
                        return null;
                    }
                    case CANCEL_MAKER -> {
                        terminate(resting, CancelReason.SELF_TRADE, null);
                        continue;
                    }
                    case CANCEL_BOTH -> {
                        terminate(resting, CancelReason.SELF_TRADE, null);
                        terminate(order, CancelReason.SELF_TRADE, null);
                        return null;
                    }
                    default -> throw new IllegalStateException("unexpected STP mode " + order.stpMode);
                }
            }
            if (resting.reachable() == 0) { // defensive: a resting iceberg must always show a peak
                refreshPeak(state, resting);
                continue;
            }
            long qty = Math.min(order.leavesQty, resting.reachable());
            if (order.side == Side.BUY) trade(state, order, resting, levelPrice, qty, Side.BUY, null);
            else trade(state, resting, order, levelPrice, qty, Side.SELL, null);
            if (resting.isWorking() && resting.isIceberg() && resting.peak == 0) refreshPeak(state, resting);
        }
        return null;
    }

    /**
     * Whether an incoming order can fill at least {@code needed} right now (all of it for a
     * fill-or-kill, its minimum quantity for an immediate-or-cancel). Icebergs' hidden quantity at
     * a price is only reached after their refreshed peaks go to the back of the level, so it counts
     * only once the whole level is passed: if an order the FOK may not trade with (STP) sits at that
     * price, matching stops there first. Hidden orders rank behind every displayed peak, refreshed
     * ones included, so reaching the first hidden order at a price means the icebergs there are used
     * up. With {@code withinRanges}, only prices inside the instrument's price ranges count; with
     * {@code withinBands}, only prices inside the Limit Up-Limit Down bands; with {@code withinCollar},
     * only prices inside a market order's collar.
     */
    private boolean fillable(InstrumentState state, Order order, boolean withinRanges, boolean withinBands,
                             boolean withinCollar, long needed) {
        long available = 0;
        long hiddenAtLevel = 0;
        BigDecimal level = null;
        boolean ranges = withinRanges && state.instrument.hasPriceRanges();
        boolean bands = withinBands && bandsActive(state);
        for (Order resting : state.book.limitOrdersInPriority(order.side.opposite())) {
            if (!order.isMarket() && !crosses(order.side, order.price, resting.price)) break;
            if (withinCollar && order.collar != null && !crosses(order.side, order.collar, resting.price)) break;
            if (bands && (resting.price.compareTo(state.lowerBand) < 0 || resting.price.compareTo(state.upperBand) > 0)) break;
            if (ranges && breach(state, resting.price, state.referencePrice) != null) break;
            if (level == null || resting.price.compareTo(level) != 0) {
                available += hiddenAtLevel; // the previous level was passed completely
                hiddenAtLevel = 0;
                level = resting.price;
                if (available >= needed) return true;
            }
            if (resting.isHidden() && hiddenAtLevel > 0) {
                available += hiddenAtLevel; // every displayed order here, icebergs' reserves included, came first
                hiddenAtLevel = 0;
                if (available >= needed) return true;
            }
            if (order.stpMode != StpMode.NONE && resting.stpGroup.equals(order.stpGroup)) {
                if (order.stpMode == StpMode.CANCEL_MAKER) continue;
                return available >= needed; // the order itself would be cancelled on reaching its own resting order
            }
            available += resting.reachable();
            hiddenAtLevel += resting.leavesQty - resting.reachable();
            if (available >= needed) return true;
        }
        return available + hiddenAtLevel >= needed;
    }

    private static boolean crosses(Side side, BigDecimal limit, BigDecimal contraPrice) {
        return side == Side.BUY ? limit.compareTo(contraPrice) >= 0 : limit.compareTo(contraPrice) <= 0;
    }

    private void trade(InstrumentState state, Order buy, Order sell, BigDecimal price, long qty, Side aggressor,
                       AuctionType auction) {
        long tradeId = nextTradeId++;
        // Take resting orders out while their quantity changes, so the book's level totals stay exact.
        boolean buyInBook = state.book.contains(buy);
        boolean sellInBook = state.book.contains(sell);
        if (buyInBook) state.book.remove(buy);
        if (sellInBook) state.book.remove(sell);
        buy.fill(qty, price);
        sell.fill(qty, price);
        if (buyInBook && buy.leavesQty > 0) state.book.add(buy);
        if (sellInBook && sell.leavesQty > 0) state.book.add(sell);
        String symbol = state.instrument.symbol();
        positions.computeIfAbsent(buy.participant, id -> new TreeMap<>()).merge(symbol, qty, Long::sum);
        positions.computeIfAbsent(sell.participant, id -> new TreeMap<>()).merge(symbol, -qty, Long::sum);
        if (reserves(sell)) reserve(sell, -qty);
        // An extended-hours trade is like a Form T trade on the consolidated tape: volume only. So is an
        // odd lot (less than a round lot; sale condition I): an auction's print is all it executed.
        boolean extended = state.phase.isExtended();
        long printed = auction != null && state.auctionVolume > 0 ? state.auctionVolume : qty;
        boolean lastSale = !extended && printed >= state.instrument.roundLot();
        state.recordTrade(price, qty, lastSale);
        BigDecimal value = price.multiply(BigDecimal.valueOf(qty));
        executedToday.merge(buy.participant, value, BigDecimal::add);
        executedToday.merge(sell.participant, value, BigDecimal::add);
        if (state.instrument.luldTier() != null && state.phase == Phase.CONTINUOUS && lastSale) {
            state.recent.addLast(new TimedPrice(now, price)); // for the reference price's five-minute mean
            state.recentSum = state.recentSum.add(price);
        }
        if (lastSale) checkShortSaleTrigger(state, price); // last-sale eligible trades in regular hours only
        if (schedulePhase == Phase.CONTINUOUS && lastSale && symbol.equals(config.circuitBreakerIndex())
            && (indexLow == null || price.compareTo(indexLow) < 0)) {
            indexLow = price; // regular trading hours only: not the closing auction
        }
        trades.put(tradeId, new TradeRecord(tradeId, symbol, price, qty, buy, sell, !lastSale));
        emit(new Event.Trade(seq(), now, tradeId, symbol, price, qty, buy.orderId, sell.orderId, buy.participant,
            sell.participant, aggressor, auction));
        int scale = state.instrument.priceScale();
        if (aggressor == Side.SELL) {
            emitFill(sell, tradeId, price, qty, Liquidity.TAKER, scale);
            emitFill(buy, tradeId, price, qty, Liquidity.MAKER, scale);
        } else {
            Liquidity buyLiquidity = aggressor == null ? Liquidity.AUCTION : Liquidity.TAKER;
            Liquidity sellLiquidity = aggressor == null ? Liquidity.AUCTION : Liquidity.MAKER;
            emitFill(buy, tradeId, price, qty, buyLiquidity, scale);
            emitFill(sell, tradeId, price, qty, sellLiquidity, scale);
        }
    }

    /** A used-up iceberg peak is replaced by a new one at the back of the queue (LSE, CME, Binance style). */
    private void refreshPeak(InstrumentState state, Order order) {
        state.book.remove(order);
        order.showPeak();
        order.prioritySeq = priority(order);
        state.book.add(order);
        emit(new Event.PeakRefreshed(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol, order.side,
            order.price, order.peak, order.leavesQty - order.peak));
    }

    private void emitFill(Order order, long tradeId, BigDecimal price, long qty, Liquidity liquidity, int scale) {
        emit(new Event.Fill(seq(), now, order.orderId, order.participant, order.clOrdId, order.symbol, order.side,
            tradeId, price, qty, order.cumQty, order.leavesQty, order.avgPrice(scale), liquidity, order.status));
    }

    private void terminate(Order order, CancelReason reason, String origClOrdId) {
        InstrumentState state = states.get(order.symbol);
        if (state.book.contains(order)) state.book.remove(order);
        if (order.waiting) state.stops.remove(order.orderId);
        if (order.isPeg()) state.pegs.remove(order.orderId);
        if (order.held) {
            state.held.remove(order.prioritySeq);
            order.held = false;
        }
        long cancelled = order.leavesQty;
        if (reserves(order)) reserve(order, -cancelled);
        order.leavesQty = 0;
        order.status = reason == CancelReason.EXPIRED ? OrderStatus.EXPIRED : OrderStatus.CANCELLED;
        emit(new Event.OrderCancelled(seq(), now, order.orderId, order.participant, order.clOrdId,
            origClOrdId == null ? order.clOrdId : origClOrdId, order.symbol, order.side, cancelled, order.cumQty,
            reason, order.status));
    }

    // ------------------------------------------------------------------ market data

    private void publishMarketData(InstrumentState state) {
        publishTop(state);
        // After a Level 3 halt no auction follows: nothing to indicate.
        if (state.phase.isCall() && !(state.phase == Phase.HALTED && marketHalt == 3)) publishIndication(state);
    }

    private void publishBookTop(InstrumentState state) {
        // Short sales follow the quoted bid, orders priced through a band the band, and pegs the
        // quotes, which re-priced orders may be: repeat until all settle. A moved order that crosses
        // odd lots or hidden bids trades with them before pegs move again, so each round leaves the
        // book uncrossed and this ends; the cap is a safeguard.
        // A peg trade can start the price test, so that is checked every round.
        for (int round = 0; round < 200; round++) {
            if (state.triggeredAt != null) {
                BigDecimal price = state.triggeredAt;
                state.triggeredAt = null;
                startShortSaleTest(state, price);
            }
            boolean banded = updateBands(state);
            boolean moved = repriceToLimits(state);
            boolean pegged = repricePegs(state);
            boolean traded = matchMovedOrders(state);
            boolean left = checkLimitState(state);
            if (!banded && !pegged && !moved && !traded && !left && state.triggeredAt == null) break;
        }
        OrderBook book = state.book;
        OrderBook.Quote bidQuote = book.quote(Side.BUY, state.instrument.roundLot());
        OrderBook.Quote askQuote = book.quote(Side.SELL, state.instrument.roundLot());
        BigDecimal bid = bidQuote == null ? null : bidQuote.price();
        BigDecimal ask = askQuote == null ? null : askQuote.price();
        long bidQty = bidQuote == null ? 0 : bidQuote.quantity();
        long askQty = askQuote == null ? 0 : askQuote.quantity();
        Event.BookTop last = state.lastTop;
        if (last != null && Objects.equals(last.bidPrice(), bid) && last.bidQty() == bidQty
            && Objects.equals(last.askPrice(), ask) && last.askQty() == askQty) {
            return;
        }
        if (last == null && bid == null && ask == null) return;
        Event.BookTop top = new Event.BookTop(seq(), now, state.instrument.symbol(), bid, bidQty, ask, askQty);
        state.lastTop = top;
        emit(top);
    }

    /** Publishes the instrument's best bid and offer; the circuit breaker index then checks its decline. */
    private void publishTop(InstrumentState state) {
        publishBookTop(state);
        if (state.instrument.symbol().equals(config.circuitBreakerIndex())) checkCircuitBreaker();
    }

    private void publishIndication(InstrumentState state) {
        AuctionClearing.Result result = AuctionClearing.determine(state.book.aggregatedInterest(Side.BUY),
            state.book.aggregatedInterest(Side.SELL), state.referencePrice, state.instrument.grid());
        AuctionType type = switch (state.phase) {
            case OPENING_CALL -> AuctionType.OPENING;
            case CLOSING_CALL -> AuctionType.CLOSING;
            case VOLATILITY_INTERRUPTION -> state.interrupted;
            case HALTED -> state.resumeAuction != null ? state.resumeAuction : AuctionType.REOPENING;
            default -> AuctionType.REOPENING;
        };
        BigDecimal price = result.price() == null ? null : state.instrument.normalise(result.price());
        Event.AuctionIndication last = state.lastIndication;
        if (last != null && last.auction() == type && Objects.equals(last.price(), price)
            && last.pairedQty() == result.volume() && last.surplusQty() == result.surplus()
            && last.surplusSide() == result.surplusSide() && Objects.equals(last.referencePrice(), state.referencePrice)) {
            return;
        }
        if (last == null && price == null) return;
        Event.AuctionIndication indication = new Event.AuctionIndication(seq(), now, state.instrument.symbol(), type,
            price, result.volume(), result.surplus(), result.surplusSide(), state.referencePrice);
        state.lastIndication = indication;
        emit(indication);
    }

    // ------------------------------------------------------------------ market data replay

    private static final class ReplayState {
        final Replay spec;
        int index;
        boolean finished;
        long applied;
        long clamped;
        long ids;
        final Map<String, Long> skipped = new java.util.TreeMap<>();
        /** The recorded order id's first ClOrdID (the venue still finds the order by it after amendments). */
        final Map<Long, String> clOrdIds = new HashMap<>();
        /** Recorded order ids whose submission was skipped (so their later messages say why). */
        final java.util.Set<Long> refused = new java.util.HashSet<>();

        ReplayState(Replay spec) {
            this.spec = spec;
            this.finished = spec.messages().isEmpty();
        }

        /** When the next message is due on this day; null if none. */
        LocalTime next(int day) {
            return finished || day != spec.day() ? null : spec.messages().get(index).time();
        }

        void skip(String reason, long count) {
            if (count > 0) skipped.merge(reason, count, Long::sum);
        }
    }

    /** Applies the replay's next message. */
    private void play(ReplayState replay) {
        Replay spec = replay.spec;
        Replay.Message message = spec.messages().get(replay.index++);
        InstrumentState state = states.get(spec.symbol());
        String skip = switch (message.type()) {
            case 1 -> submitRecorded(replay, state, message);
            case 2 -> reduceRecorded(replay, message);
            case 3 -> {
                Order order = recorded(replay, message.orderId());
                if (order == null) yield missing(replay, message.orderId());
                cancel(spec.maker(), order.clOrdId, replayId(replay, message.orderId()));
                yield order.isWorking() ? "rejected" : null;
            }
            case 4 -> spec.executions() == Replay.Executions.REMOVE ? reduceRecorded(replay, message)
                : executeRecorded(replay, state, message);
            case 5 -> "hiddenExecution";
            case 6 -> "crossTrade";
            default -> haltRecorded(state, message);
        };
        if (skip == null) replay.applied++;
        else replay.skip(skip, 1);
        if (replay.index == spec.messages().size()) finish(replay);
    }

    private String submitRecorded(ReplayState replay, InstrumentState state, Replay.Message message) {
        Replay spec = replay.spec;
        if (replay.clOrdIds.containsKey(message.orderId()) || replay.refused.contains(message.orderId())) return "duplicateOrder";
        String skip = message.size() == 0 ? "rejected" : checkPrice(state, message.price()) != null ? "priceNotAccepted" : null;
        if (skip == null) {
            String clOrdId = "L" + message.orderId();
            OrderView accepted = submit(new NewOrder(spec.maker(), clOrdId, spec.symbol(), message.side(), OrderType.LIMIT,
                TimeInForce.DAY, message.size(), message.price(), null));
            if (accepted != null) {
                replay.clOrdIds.put(message.orderId(), clOrdId);
                return null;
            }
            skip = "rejected";
        }
        replay.refused.add(message.orderId());
        return skip;
    }

    /** Takes a cancellation's (or, with REMOVE, an execution's) quantity off the recorded order. */
    private String reduceRecorded(ReplayState replay, Replay.Message message) {
        Replay spec = replay.spec;
        Order order = recorded(replay, message.orderId());
        if (order == null) return missing(replay, message.orderId());
        long take = Math.min(message.size(), order.leavesQty);
        if (take < message.size()) replay.clamped++;
        if (take == 0) return null;
        String id = replayId(replay, message.orderId());
        if (take == order.leavesQty) {
            cancel(spec.maker(), order.clOrdId, id);
            return order.isWorking() ? "rejected" : null;
        }
        // A smaller quantity at the same price (null: kept, not checked again) keeps the order's place in the queue.
        replace(spec.maker(), order.clOrdId, id, order.usedQty() + order.leavesQty - take, null);
        return find(spec.maker(), id) == order ? null : "rejected";
    }

    /** An execution as an immediate-or-cancel order from the taker against the recorded order's side. */
    private String executeRecorded(ReplayState replay, InstrumentState state, Replay.Message message) {
        Replay spec = replay.spec;
        Order order = recorded(replay, message.orderId());
        if (order == null) return missing(replay, message.orderId());
        if (state.phase != Phase.CONTINUOUS) return "notContinuous";
        if (message.size() == 0) return "rejected";
        if (checkPrice(state, message.price()) != null) return "priceNotAccepted";
        // No more than what is left of the recorded order, so nothing queued behind it trades.
        long size = Math.min(message.size(), order.leavesQty);
        if (size < message.size()) replay.clamped++;
        OrderView sent = submit(new NewOrder(spec.taker(), "X" + (++replay.ids), spec.symbol(), message.side().opposite(),
            OrderType.LIMIT, TimeInForce.IOC, size, message.price(), null));
        return sent == null ? "rejected" : null;
    }

    private String haltRecorded(InstrumentState state, Replay.Message message) {
        int marker = message.price().intValue();
        if (marker == -1 && state.phase == Phase.CONTINUOUS && !state.halted) {
            haltNow(state.instrument.symbol());
            return null;
        }
        if (marker == 1 && state.halted && marketHalt == 0) {
            resumeNow(state.instrument.symbol());
            return null;
        }
        return marker == 0 ? "quotingResumes" : "haltNotApplied";
    }

    /** The recorded order, if it is still working. */
    private Order recorded(ReplayState replay, long orderId) {
        String clOrdId = replay.clOrdIds.get(orderId);
        Order order = clOrdId == null ? null : find(replay.spec.maker(), clOrdId);
        return order != null && order.isWorking() ? order : null;
    }

    /** Why a message's order is not there: never entered by the replay, or gone since. */
    private static String missing(ReplayState replay, long orderId) {
        return replay.clOrdIds.containsKey(orderId) ? "orderGone" : replay.refused.contains(orderId) ? "notEntered" : "unknownOrder";
    }

    private static String replayId(ReplayState replay, long orderId) {
        return "L" + orderId + "." + (++replay.ids);
    }

    private void finish(ReplayState replay) {
        replay.finished = true;
        emit(new Event.ReplayFinished(seq(), now, replay.spec.symbol(), replay.spec.messages().size(), replay.applied,
            replay.skipped, replay.clamped));
    }

    // ------------------------------------------------------------------ background flow

    private static final class FlowState {
        final Flow spec;
        final java.util.Random random;
        BigDecimal mid;
        LocalTime next;
        long ids;
        /** The maker's current ClOrdID for each quote: bid level i at 2i, ask level i at 2i + 1. */
        final String[] quotes;

        FlowState(Flow spec, BigDecimal mid, LocalTime first) {
            this.spec = spec;
            this.random = new java.util.Random(spec.seed());
            this.mid = mid;
            this.next = first;
            this.quotes = new String[2 * spec.levels()];
        }

        String nextId() {
            return "F" + (++ids);
        }
    }

    private void tick(FlowState flow) {
        Flow spec = flow.spec;
        InstrumentState state = states.get(spec.symbol());
        Instrument instrument = state.instrument;
        java.util.Random random = flow.random;
        // Draw every random number on every tick, whatever the phase, so one tick's outcome never
        // shifts the sequence for the next.
        int step = spec.volatilityTicks() == 0 ? 0 : random.nextInt(2 * spec.volatilityTicks() + 1) - spec.volatilityTicks();
        long[] lots = new long[2 * spec.levels()];
        for (int i = 0; i < lots.length; i++) lots[i] = lots(spec, random);
        boolean takes = random.nextDouble() < spec.takerProbability();
        Side takerSide = random.nextBoolean() ? Side.BUY : Side.SELL;
        long takerLots = lots(spec, random);
        // Flows stop at the scheduled close, even while an interruption extends an instrument's closing auction.
        // Flow orders are for regular hours: none in extended hours.
        if (schedulePhase == Phase.CLOSED || state.phase == Phase.CLOSED || state.phase.isExtended()) return;

        BigDecimal moved = instrument.step(flow.mid, step);
        BigDecimal floor = instrument.step(BigDecimal.ZERO, spec.spreadTicks() + spec.levels());
        boolean up = moved.compareTo(flow.mid) > 0;
        flow.mid = moved.compareTo(floor) < 0 ? floor : moved;

        BigDecimal bidTop = instrument.step(flow.mid, -(spec.spreadTicks() / 2));
        BigDecimal askTop = instrument.step(bidTop, spec.spreadTicks());
        // Re-quote the side the mid moves towards last: asks first when it rises, bids first when it
        // falls. The new quotes on the other side are then out of the way, so the maker never trades
        // with itself however far the mid jumps.
        for (Side side : up ? List.of(Side.SELL, Side.BUY) : List.of(Side.BUY, Side.SELL)) {
            for (int i = 0; i < spec.levels(); i++) {
                if (side == Side.BUY) quote(flow, state, 2 * i, Side.BUY, lots[2 * i], instrument.step(bidTop, -i));
                else quote(flow, state, 2 * i + 1, Side.SELL, lots[2 * i + 1], instrument.step(askTop, i));
            }
        }
        if (takes && state.phase == Phase.CONTINUOUS) {
            int reach = spec.levels() - 1;
            BigDecimal price = takerSide == Side.BUY ? instrument.step(askTop, reach) : instrument.step(bidTop, -reach);
            flowOrder(flow, state, spec.taker(), takerSide, TimeInForce.IOC, takerLots, price);
        }
    }

    /** Amends the maker's quote in this slot to the new price and size, or enters it if there is none. */
    private void quote(FlowState flow, InstrumentState state, int slot, Side side, long lots, BigDecimal price) {
        String maker = flow.spec.maker();
        Order current = flow.quotes[slot] == null ? null : find(maker, flow.quotes[slot]);
        boolean working = current != null && current.isWorking();
        // Outside the collar, or priced through the market as the venue would reject: a real market maker would not quote it.
        if (checkPrice(state, price) != null || limitProtection(state, side, TimeInForce.DAY, price) != null) {
            if (working) cancel(maker, current.clOrdId, flow.nextId());
            // A refused cancel (e.g. throttled) keeps the quote tracked, to retry on the next tick.
            if (!working || !current.isWorking()) flow.quotes[slot] = null;
            return;
        }
        long quantity = lots * state.instrument.lotSize();
        String id = flow.nextId();
        if (working) {
            // Order quantity includes what already traded (or was busted), so the quote shows the intended size.
            replace(maker, current.clOrdId, id, current.usedQty() + quantity, price);
            if (find(maker, id) == null) {
                // Replace rejected (e.g. cumQty + size over the maker's maxOrderQty): never leave a stale
                // quote behind; cancel it and quote afresh.
                cancel(maker, current.clOrdId, flow.nextId());
                // If the cancel is refused too (e.g. throttled), keep tracking the old quote and try
                // again on the next tick rather than leave it in the book untracked.
                if (current.isWorking()) return;
                id = flow.nextId();
                submit(new NewOrder(maker, id, flow.spec.symbol(), side, OrderType.LIMIT, TimeInForce.DAY, quantity, price, null));
            }
        } else {
            submit(new NewOrder(maker, id, flow.spec.symbol(), side, OrderType.LIMIT, TimeInForce.DAY, quantity, price, null));
        }
        // Track the id only if the venue took it, so a rejected order is not mistaken for a quote.
        flow.quotes[slot] = find(maker, id) != null ? id : null;
    }

    private static long lots(Flow spec, java.util.Random random) {
        return spec.minLots() + random.nextInt(spec.maxLots() - spec.minLots() + 1);
    }

    private void flowOrder(FlowState flow, InstrumentState state, String participant, Side side, TimeInForce tif, long lots,
                           BigDecimal price) {
        if (checkPrice(state, price) != null) return; // outside the collar: a real market maker would not send it
        if (limitProtection(state, side, tif, price) != null) return; // nor one the venue would reject
        long quantity = lots * state.instrument.lotSize();
        submit(new NewOrder(participant, flow.nextId(), flow.spec.symbol(), side, OrderType.LIMIT, tif, quantity, price, null));
    }

    // ------------------------------------------------------------------ helpers

    private RejectCode checkPrice(InstrumentState state, BigDecimal price) {
        if (price == null || price.signum() <= 0) return RejectCode.INVALID_PRICE;
        if (!state.instrument.isOnTick(price)) return RejectCode.INVALID_TICK;
        BigDecimal collar = state.instrument.collarPercent();
        BigDecimal reference = state.referencePrice;
        if (collar != null && reference != null) {
            BigDecimal deviation = price.subtract(reference).abs().multiply(BigDecimal.valueOf(100));
            if (deviation.compareTo(collar.multiply(reference)) > 0) return RejectCode.PRICE_OUTSIDE_COLLAR;
        }
        return null;
    }

    private static String priceProblem(RejectCode code, InstrumentState state, BigDecimal price) {
        return switch (code) {
            case INVALID_PRICE -> "Limit orders need a positive price";
            case INVALID_TICK -> "Price " + price.toPlainString() + " is not a multiple of the tick size "
                + state.instrument.tickTextAt(price);
            case PRICE_OUTSIDE_COLLAR -> "Price " + price.toPlainString() + " is more than "
                + state.instrument.collarPercent().toPlainString() + "% from the reference price "
                + state.referencePrice.toPlainString();
            default -> code.name();
        };
    }

    private String tifProblem(InstrumentState state, NewOrder request, int expireDay) {
        Phase phase = state.phase;
        if (phase == Phase.CLOSED) return "The market is closed";
        // In an extended-hours session only extended-hours orders trade; regular-hours ones wait for regular hours.
        boolean trades = phase == Phase.CONTINUOUS || phase.isExtended() && request.extendedHours();
        if (request.orderType() == OrderType.MIDPOINT_PEG && phase != Phase.CONTINUOUS) {
            return "Midpoint peg orders are only accepted in continuous trading (now " + phase + ")";
        }
        if (request.postOnly() && !trades) {
            return "Post-only orders are only accepted in continuous trading" + (phase.isExtended()
                ? ", in extended hours only if eligible for them" : "") + " (now " + phase + ")";
        }
        if (phase == Phase.POST_MARKET && !request.extendedHours() && (request.timeInForce() == TimeInForce.DAY
            || request.timeInForce() == TimeInForce.GTD && expireDay == day || request.orderType() == OrderType.MARKET)) {
            return "Regular trading hours are over for today: only extended-hours orders, and GTC or GTD limit and stop"
                + " orders for a later day, are accepted in the post-market session";
        }
        return switch (request.timeInForce()) {
            case IOC, FOK -> trades ? null
                : request.timeInForce() + " orders are only accepted in continuous trading" + (phase.isExtended()
                    ? ", in extended hours only if eligible for them" : "") + " (now " + phase + ")";
            case AT_THE_OPEN -> phase == Phase.OPENING_CALL || phase == Phase.PRE_MARKET
                || (phase == Phase.VOLATILITY_INTERRUPTION && state.interrupted == AuctionType.OPENING)
                || (phase == Phase.HALTED && state.resumeAuction == AuctionType.OPENING) ? null
                : "At-the-open orders are only accepted before the opening auction (now " + phase + ")";
            case AT_THE_CLOSE -> phase == Phase.POST_MARKET ? "The closing auction is over (now " + phase + ")" : null;
            default -> null;
        };
    }


    /**
     * Counts one order entry message against the participant's limit, over a sliding second of
     * virtual time. A message over the limit is not counted, so a client that keeps sending gets
     * through again one second after the messages that filled the window.
     */
    private boolean throttled(Participant participant) {
        int limit = participant.maxMessagesPerSecond();
        if (limit == 0) return false;
        ArrayDeque<Long> times = messageTimes.computeIfAbsent(participant.id(), id -> new ArrayDeque<>());
        long at = now.toNanoOfDay();
        while (!times.isEmpty() && times.peekFirst() <= at - 1_000_000_000L) times.pollFirst();
        if (times.size() >= limit) return true;
        times.addLast(at);
        return false;
    }

    private static String throttleText(Participant participant) {
        return "Message rate exceeds " + participant.maxMessagesPerSecond() + " per second";
    }

    /**
     * The worst price a market order arriving now may trade at: the best contra price (displayed,
     * as the NBBO is; else any) moved the venue's market collar away from it, on the tick grid;
     * null for no collar.
     */
    private BigDecimal marketCollar(InstrumentState state, Side side) {
        PriceProtection.Band band = config.priceProtection().marketCollar();
        if (band == null) return null;
        Side contra = side.opposite();
        BigDecimal best = quotePrice(state, contra);
        if (best == null) best = state.book.displayedBestPrice(contra); // only odd lots
        if (best == null) best = state.book.bestPrice(contra);
        if (best == null) return null;
        BigDecimal distance = band.distance(best, best);
        if (side == Side.BUY) return state.instrument.floorToTick(best.add(distance));
        BigDecimal floor = best.subtract(distance);
        return floor.signum() <= 0 ? null : state.instrument.ceilToTick(floor);
    }

    /**
     * Why a limit order at {@code price} is priced too far through the market (limit order price
     * protection); null if it is not, or no check applies now. Auction-only orders, call phases and
     * halts are not checked, as the crosses are excluded at Nasdaq and NYSE.
     */
    private String limitProtection(InstrumentState state, Side side, TimeInForce tif, BigDecimal price) {
        PriceProtection.Band band = config.priceProtection().limitProtection();
        if (band == null || price == null || state.halted) return null;
        if (tif == TimeInForce.AT_THE_OPEN || tif == TimeInForce.AT_THE_CLOSE) return null;
        if (state.phase != Phase.CONTINUOUS && (band.regularHoursOnly() || !state.phase.isExtended())) return null;
        BigDecimal reference = quotePrice(state, side.opposite());
        String from = side == Side.BUY ? "the best offer" : "the best bid";
        if (reference == null) {
            if (!band.lastSaleFallback()) return null;
            reference = state.last != null ? state.last : state.previousClose;
            from = state.last != null ? "the last trade" : "the previous close";
            if (reference == null) return null;
        }
        // NYSE's percentage tier goes by the reference price itself (SR-NYSE-2024-09).
        BigDecimal distance = band.distance(reference, reference);
        int scale = state.instrument.priceScale();
        if (distance.scale() < scale) distance = distance.setScale(scale);
        BigDecimal limit = side == Side.BUY ? reference.add(distance) : reference.subtract(distance);
        int against = side == Side.BUY ? price.compareTo(limit) : limit.compareTo(price);
        if (band.atThreshold() ? against < 0 : against <= 0) return null;
        String way = side == Side.BUY ? "above" : "below";
        String percent = band.percentAt(reference).stripTrailingZeros().toPlainString() + "%";
        String size = band.minimum().signum() == 0 ? " (" + percent + ")"
            : " (the greater of " + percent + " and " + band.minimum().toPlainString() + ")";
        // The most aggressive price on the tick grid that is still accepted.
        Instrument instrument = state.instrument;
        BigDecimal best = side == Side.BUY ? instrument.floorToTick(limit) : instrument.ceilToTick(limit);
        if (band.atThreshold() && best.compareTo(limit) == 0) best = side == Side.BUY ? instrument.tickBelow(limit) : instrument.tickAbove(limit);
        String allowed = (side == Side.BUY ? "up to " : "down to ") + best.toPlainString();
        return (side == Side.BUY ? "Buy" : "Sell") + " price " + price.toPlainString() + " is "
            + (band.atThreshold() ? "" : "more than ") + distance.toPlainString() + size
            + (band.atThreshold() ? " or more " : " ") + way + " " + from + " " + reference.toPlainString()
            + ": limit order price protection allows " + allowed;
    }

    /** Why a new at-the-open or at-the-close order comes too late for its auction (the venue's cutoffs); null if it does not. */
    private String entryCutoff(NewOrder request) {
        AuctionCutoffs cutoffs = config.auctionCutoffs();
        boolean market = request.orderType() == OrderType.MARKET;
        return switch (request.timeInForce()) {
            case AT_THE_OPEN -> late(market ? "Market-on-open" : "Limit-on-open",
                market ? cutoffs.marketOnOpen() : cutoffs.limitOnOpen(), schedule().open(), "opening", "accepted");
            case AT_THE_CLOSE -> late(market ? "Market-on-close" : "Limit-on-close",
                market ? cutoffs.marketOnClose() : cutoffs.limitOnClose(), schedule().close(), "closing", "accepted");
            // In the pre-market session a regular-hours order waits for the opening auction, so a
            // market order is a market-on-open order in all but name (Cboe BZX 11.23(b)).
            default -> market && !request.extendedHours() && states.get(request.symbol()).phase == Phase.PRE_MARKET
                ? late("Regular-hours market", cutoffs.marketOnOpen(), schedule().open(), "opening", "accepted")
                : null;
        };
    }

    /**
     * Why an order can no longer be cancelled or replaced (the venue's cutoffs); null if it can.
     * At-the-open and at-the-close orders are locked before their auction, and so are regular-hours
     * orders held in the pre-market session for the opening auction (Nasdaq Rule 4752, Cboe BZX 11.23(b)).
     */
    private String cancelCutoff(Order order) {
        AuctionCutoffs cutoffs = config.auctionCutoffs();
        return switch (order.tif) {
            case AT_THE_OPEN -> late("At-the-open", cutoffs.cancelOnOpen(), schedule().open(), "opening", "cancelled or replaced");
            case AT_THE_CLOSE -> late("At-the-close", cutoffs.cancelOnClose(), schedule().close(), "closing", "cancelled or replaced");
            default -> order.held && !order.extendedHours && states.get(order.symbol).phase == Phase.PRE_MARKET
                ? late("Regular-hours", cutoffs.cancelOnOpen(), schedule().open(), "opening", "cancelled or replaced")
                : null;
        };
    }

    private String late(String what, java.time.Duration before, LocalTime auction, String which, String done) {
        LocalTime cutoff = AuctionCutoffs.at(before, auction);
        if (cutoff == null || now.isBefore(cutoff)) return null;
        String text = what + " orders are not " + done;
        if (before.isZero()) return text + " at the " + which + " auction at " + clock(auction);
        // A cutoff longer than the time since midnight applies all day: its length would mislead.
        if (cutoff.equals(LocalTime.MIDNIGHT) && before.toNanos() >= auction.toNanoOfDay()) {
            return text + " on the day of the " + which + " auction at " + clock(auction);
        }
        return text + " from " + clock(cutoff) + ", " + length(before) + " before the " + which + " auction at " + clock(auction);
    }

    /** 15:50:00, or 15:59:59.500 with a fraction of a second. */
    private static String clock(LocalTime time) {
        String text = time.withNano(0).format(java.time.format.DateTimeFormatter.ISO_LOCAL_TIME);
        return time.getNano() == 0 ? text : text + String.format(".%03d", time.getNano() / 1_000_000);
    }

    /** 10 minutes, 90 seconds, 1.5 seconds or 500 milliseconds. */
    static String length(java.time.Duration duration) {
        long millis = duration.toMillis();
        if (millis % 60_000 == 0) return plural(millis / 60_000, "minute");
        if (millis % 1000 == 0) return plural(millis / 1000, "second");
        if (millis < 1000) return plural(millis, "millisecond");
        return java.math.BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString() + " seconds";
    }

    private static String plural(long count, String unit) {
        return count + " " + unit + (count == 1 ? "" : "s");
    }

    private OrderView reject(NewOrder request, RejectCode code, String text) {
        emit(new Event.OrderRejected(seq(), now, request.participant(), request.clOrdId(), request.symbol(),
            request.side(), code, text));
        return null;
    }

    private void replaceRejected(String participant, String clOrdId, String origClOrdId, Order order, RejectCode code,
                                 String text) {
        emit(new Event.CancelRejected(seq(), now, participant, clOrdId, origClOrdId,
            order == null ? null : order.symbol, Event.RequestType.REPLACE, code,
            order == null ? null : order.status, text));
    }

    private boolean isUsed(String participant, String clOrdId) {
        Map<String, Order> used = ordersByClOrdId.get(participant);
        return used != null && used.containsKey(clOrdId);
    }

    private Order find(String participant, String clOrdId) {
        if (clOrdId == null) return null;
        Order today = ordersByClOrdId.getOrDefault(participant, Map.of()).get(clOrdId);
        return today != null ? today : earlierClOrdIds.getOrDefault(participant, Map.of()).get(clOrdId);
    }

    private void adoptClOrdId(Order order, String clOrdId) {
        order.clOrdId = clOrdId;
        order.clOrdIds.add(clOrdId);
        ordersByClOrdId.computeIfAbsent(order.participant, id -> new HashMap<>()).put(clOrdId, order);
    }

    private long available(String participant, String symbol) {
        long held = positions.getOrDefault(participant, new TreeMap<>()).getOrDefault(symbol, 0L);
        long reserved = reservedSells.getOrDefault(participant, Map.of()).getOrDefault(symbol, 0L);
        return held - reserved;
    }

    private void reserve(Order order, long delta) {
        if (delta == 0) return;
        reservedSells.computeIfAbsent(order.participant, id -> new HashMap<>()).merge(order.symbol, delta, Long::sum);
    }

    private OrderView view(Order order) {
        InstrumentState state = states.get(order.symbol);
        long ahead = state.book.contains(order) ? state.book.queueAhead(order) : 0;
        return order.view(state.instrument.priceScale(), ahead);
    }

    private InstrumentState state(String symbol) {
        InstrumentState state = states.get(symbol);
        if (state == null) throw new IllegalArgumentException("Unknown symbol " + symbol);
        return state;
    }

    private long seq() {
        return nextSeq++;
    }

    private void emit(Event event) {
        noteExposure(event);
        noteQuoteFills(event);
        events.add(event);
        for (Consumer<Event> listener : listeners) listener.accept(event);
    }

    private static final class TradeRecord {
        final long tradeId;
        final String symbol;
        BigDecimal price;
        final long quantity;
        final Order buy;
        final Order sell;
        boolean busted;
        /** Not last-sale eligible (an extended-hours session's, or an odd lot): counts in volume, not in the high, low or last price. */
        final boolean volumeOnly;

        TradeRecord(long tradeId, String symbol, BigDecimal price, long quantity, Order buy, Order sell, boolean volumeOnly) {
            this.volumeOnly = volumeOnly;
            this.tradeId = tradeId;
            this.symbol = symbol;
            this.price = price;
            this.quantity = quantity;
            this.buy = buy;
            this.sell = sell;
        }
    }

    private record TimedPrice(LocalTime time, BigDecimal price) {
    }

    private static final class InjectedRejects {
        int remaining;
        final String text;

        InjectedRejects(int remaining, String text) {
            this.remaining = remaining;
            this.text = text;
        }
    }

    private static final class InstrumentState {
        /** While an auction allocates its volume: all of it, which decides whether its prints are odd lots. */
        long auctionVolume;
        final Instrument instrument;
        final OrderBook book = new OrderBook();
        /**
         * Orders accepted but kept off the book, by priority: at-the-close orders until the closing
         * call, and regular-hours orders during an extended-hours session until regular hours start.
         */
        final TreeMap<Long, Order> held = new TreeMap<>();
        Phase phase;
        boolean halted;
        /** Halted by the market-wide circuit breaker (not the operator): re-opens when that halt ends. */
        boolean marketHalted;
        /** The auction that ends the market-wide halt: OPENING if the instrument had not opened yet. */
        AuctionType resumeAuction;
        BigDecimal referencePrice;
        /** The previous day's closing price (on the first day, the instrument's reference price): the price test's base. */
        BigDecimal previousClose;
        /** The short sale price test applies until the end of this trading day; 0 if it never has. */
        int shortSaleTestThrough;
        /** A trade that starts the short sale price test once the current order or auction is done. */
        BigDecimal triggeredAt;
        /**
         * The last floor the price test held short sales at today: with no bid, an order it holds
         * stays there, while one held only by a band still follows the band.
         */
        BigDecimal lastShortFloor;
        /** The best bid when continuous trading last ended: re-pricing short sales in a call phase. */
        BigDecimal lastContinuousBid;
        boolean repricing;
        /** Orders moved by the price test or the bands, to trade with what they reach once pegs have moved. */
        final List<Order> movedOrders = new ArrayList<>();
        /** Working midpoint pegs by order id, in the book or waiting for a midpoint (entries may be done: skipped). */
        final TreeMap<Long, Order> pegs = new TreeMap<>();
        boolean repegging;
        /** Limit Up-Limit Down: the reference price and bands; null until there is a reference. */
        BigDecimal luldReference;
        BigDecimal lowerBand;
        BigDecimal upperBand;
        /** When the reference last changed: a new one stays at least 30 seconds. */
        LocalTime luldSetAt;
        /** The bands in effect are doubled (the last 25 minutes before the closing call). */
        boolean doubled;
        /** The five-minute mean moved 1% from the reference before the bands were 30 seconds old. */
        boolean luldPending;
        /** Continuous trades of the last five minutes, oldest first, and the sum of their prices. */
        final ArrayDeque<TimedPrice> recent = new ArrayDeque<>();
        BigDecimal recentSum = BigDecimal.ZERO;
        LimitState limitState = LimitState.NORMAL;
        LocalTime limitSince;
        BigDecimal limitBand;
        /** A Limit Up-Limit Down trading pause is running: its reopening auction must be inside the collars. */
        boolean luldPause;
        BigDecimal collarLower;
        BigDecimal collarUpper;
        /** The band of the limit state that paused trading: the reference if the reopening does not trade. */
        BigDecimal pauseBand;
        /** The price of the last auction (null if it did not trade), until continuous trading starts after it. */
        BigDecimal uncrossPrice;
        Event.PriceBand lastBand;
        /** Continuous trading is starting: its bands are sent after the phase change. */
        boolean deferBand;
        boolean bandPending;
        /**
         * The bands or the phase changed (or a post-only order is waiting to move back): resting
         * orders may need to move. Without it, a deep book is not walked on every update.
         */
        boolean limitsDirty = true;
        /** Reference for the static price range: the last auction price of the day, else the instrument's reference. */
        BigDecimal staticReference;
        /** The auction a volatility interruption extends (VOLATILITY if it interrupted continuous trading). */
        AuctionType interrupted;
        /** End of the interruption's call phase; null when there is none or it is extended. */
        LocalTime interruptionEnds;
        /** Stop orders waiting for their stop price, by order id (= order of entry). */
        final TreeMap<Long, Order> stops = new TreeMap<>();
        /** Trade prices, in order, since stops were last checked. */
        final List<BigDecimal> tradePrices = new ArrayList<>();
        Event.BookTop lastTop;
        Event.AuctionIndication lastIndication;
        Event.AuctionCompleted lastAuction;
        BigDecimal openPrice;
        BigDecimal closePrice;
        BigDecimal high;
        BigDecimal low;
        BigDecimal last;
        long volume;
        long trades;
        BigDecimal notional = BigDecimal.ZERO;

        InstrumentState(Instrument instrument, Phase phase) {
            this.instrument = instrument;
            this.phase = phase;
            this.referencePrice = instrument.referencePrice();
            this.staticReference = instrument.referencePrice();
            this.previousClose = instrument.referencePrice();
        }

        /**
         * Counts a trade in the day's statistics. One that is not last-sale eligible (in an
         * extended-hours session, or an odd lot) counts in volume, trade count and VWAP only: it is
         * not the last price, high or low, sets no reference price for auctions and price ranges,
         * and triggers no stop orders.
         */
        void recordTrade(BigDecimal price, long qty, boolean lastSale) {
            if (lastSale) {
                tradePrices.add(price);
                referencePrice = price;
                last = price;
                high = high == null || price.compareTo(high) > 0 ? price : high;
                low = low == null || price.compareTo(low) < 0 ? price : low;
            }
            volume += qty;
            trades++;
            notional = notional.add(price.multiply(BigDecimal.valueOf(qty)));
        }
    }
}
