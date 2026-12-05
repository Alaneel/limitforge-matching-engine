package limitforge.core;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A trading participant (a FIX session, a test actor, a simulated counterparty).
 *
 * @param stpGroup      participants in the same group cannot trade with each other unless the
 *                      aggressor's STP mode is {@link StpMode#NONE}. Defaults to the id.
 * @param stpMode       the participant's default self-trade prevention mode; {@code null} means
 *                      "use the venue default".
 * @param positionCheck when true, sell orders are only accepted if the participant holds the
 *                      quantity (net of quantity already reserved by its open sell orders).
 * @param currencies    currencies the participant may trade; empty means any.
 * @param maxOrderQty   largest accepted order quantity; 0 means unlimited.
 * @param positions     opening positions per symbol.
 * @param maxMessagesPerSecond most order entry messages (new orders, cancels, replaces) accepted in
 *                      any one second of virtual time; 0 means unlimited.
 * @param risk          pre-trade risk settings: order notional, credit limit, duplicates, restricted symbols.
 * @param quoteProtection market maker protection for the participant's quotes; null for none
 */
public record Participant(
    String id,
    String stpGroup,
    StpMode stpMode,
    boolean positionCheck,
    Set<String> currencies,
    long maxOrderQty,
    Map<String, Long> positions,
    int maxMessagesPerSecond,
    RiskLimits risk,
    QuoteProtection quoteProtection
) {
    public Participant {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) throw new IllegalArgumentException("participant id must not be blank");
        stpGroup = stpGroup == null || stpGroup.isBlank() ? id : stpGroup;
        currencies = currencies == null ? Collections.emptySortedSet() : Collections.unmodifiableSortedSet(new TreeSet<>(currencies));
        positions = positions == null ? Map.of() : Map.copyOf(new TreeMap<>(positions));
        if (maxOrderQty < 0) throw new IllegalArgumentException(id + ": maxOrderQty must not be negative");
        if (maxMessagesPerSecond < 0) {
            throw new IllegalArgumentException(id + ": maxMessagesPerSecond must not be negative");
        }
        risk = risk == null ? RiskLimits.NONE : risk;
    }

    public Participant(String id, String stpGroup, StpMode stpMode, boolean positionCheck, Set<String> currencies,
                       long maxOrderQty, Map<String, Long> positions, int maxMessagesPerSecond, RiskLimits risk) {
        this(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, risk, null);
    }

    public Participant(String id, String stpGroup, StpMode stpMode, boolean positionCheck, Set<String> currencies,
                       long maxOrderQty, Map<String, Long> positions, int maxMessagesPerSecond) {
        this(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, null);
    }

    public Participant(String id, String stpGroup, StpMode stpMode, boolean positionCheck, Set<String> currencies,
                       long maxOrderQty, Map<String, Long> positions) {
        this(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, 0);
    }

    public static Participant of(String id) {
        return new Participant(id, null, null, false, Set.of(), 0, Map.of());
    }

    public Participant withPosition(String symbol, long quantity) {
        Map<String, Long> copy = new TreeMap<>(positions);
        copy.put(symbol, quantity);
        return new Participant(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, copy, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withPositionCheck(boolean enabled) {
        return new Participant(id, stpGroup, stpMode, enabled, currencies, maxOrderQty, positions, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withStpGroup(String group) {
        return new Participant(id, group, stpMode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withStpMode(StpMode mode) {
        return new Participant(id, stpGroup, mode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withCurrencies(Set<String> allowed) {
        return new Participant(id, stpGroup, stpMode, positionCheck, allowed, maxOrderQty, positions, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withMaxOrderQty(long max) {
        return new Participant(id, stpGroup, stpMode, positionCheck, currencies, max, positions, maxMessagesPerSecond, risk, quoteProtection);
    }

    public Participant withMaxMessagesPerSecond(int max) {
        return new Participant(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, max, risk, quoteProtection);
    }

    public Participant withQuoteProtection(QuoteProtection protection) {
        return new Participant(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, risk,
            protection);
    }

    public Participant withRisk(RiskLimits limits) {
        return new Participant(id, stpGroup, stpMode, positionCheck, currencies, maxOrderQty, positions, maxMessagesPerSecond, limits, quoteProtection);
    }
}
