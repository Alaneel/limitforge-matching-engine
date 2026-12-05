package limitforge.core;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.TreeMap;
import java.time.temporal.ChronoUnit;
import java.util.Set;

/**
 * Which calendar date each trading day is. Day 1 is {@code firstDate}; later days skip Saturdays,
 * Sundays and the listed holidays. The venue itself only counts days ({@link Venue#day()}); dates
 * are needed where the outside world sees them, such as FIX timestamps and expiry dates.
 *
 * @param firstDate the first trading day, or null for the first trading date on or after the day the
 *                  venue starts (UTC)
 * @param holidays    dates without trading
 * @param earlyCloses trading dates whose closing auction is earlier, with its time; the closing
 *                    call starts the usual interval before it
 */
public record TradingCalendar(LocalDate firstDate, Set<LocalDate> holidays, Map<LocalDate, LocalTime> earlyCloses) {
    public static final TradingCalendar DEFAULT = new TradingCalendar(null, Set.of());

    public TradingCalendar(LocalDate firstDate, Set<LocalDate> holidays) {
        this(firstDate, holidays, Map.of());
    }

    public TradingCalendar {
        holidays = holidays == null ? Set.of() : Set.copyOf(holidays);
        earlyCloses = earlyCloses == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(earlyCloses));
        for (LocalDate date : earlyCloses.keySet()) {
            if (!isTradingDate(date, holidays)) {
                throw new IllegalArgumentException("early close on " + date + ", which is a weekend day or holiday");
            }
        }
        if (!earlyCloses.isEmpty() && firstDate == null) {
            // Without a first date, which trading day an early close falls on is unknown.
            throw new IllegalArgumentException("early closes need the first trading date");
        }
        if (firstDate != null && !isTradingDate(firstDate, holidays)) {
            throw new IllegalArgumentException("the first trading date " + firstDate + " is a weekend day or holiday");
        }
    }

    /**
     * This calendar with its first date fixed: if it had none, the first trading date on or after
     * {@code today} (a venue started on a Saturday trades for Monday's date).
     */
    public TradingCalendar startingOn(LocalDate today) {
        if (firstDate != null) return this;
        LocalDate first = today;
        while (!isTradingDate(first)) first = first.plusDays(1);
        return new TradingCalendar(first, holidays, earlyCloses);
    }

    /**
     * The schedule of trading day {@code day}: {@code normal}, or on an early close day the closing
     * auction at the early time and the closing call the usual interval before it.
     */
    public Schedule scheduleOf(int day, Schedule normal) {
        if (earlyCloses.isEmpty()) return normal;
        LocalTime close = earlyCloses.get(date(day));
        return close == null ? normal : earlyClose(normal, close);
    }

    static Schedule earlyClose(Schedule normal, LocalTime close) {
        Duration call = Duration.between(normal.closingCall(), normal.close());
        // A post-market session keeps its length: 1:00 to 5:00 p.m. for 4:00 to 8:00 p.m.
        LocalTime post = normal.postMarket() == null ? null : close.plus(Duration.between(normal.close(), normal.postMarket()));
        return new Schedule(normal.open(), close.minus(call), close, normal.preMarket(), post);
    }

    /** Not a Saturday, Sunday or holiday. */
    public boolean isTradingDate(LocalDate date) {
        return isTradingDate(date, holidays);
    }

    private static boolean isTradingDate(LocalDate date, Set<LocalDate> holidays) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !holidays.contains(date);
    }

    /** The date of trading day {@code day} (1 is the first). */
    public LocalDate date(int day) {
        LocalDate date = first();
        for (int i = 1; i < day; i++) {
            do {
                date = date.plusDays(1);
            } while (!isTradingDate(date));
        }
        return date;
    }

    /**
     * The trading day of a date: its number if it is a trading date, otherwise the last trading day
     * before it. Dates before the first give 0.
     */
    public int day(LocalDate date) {
        LocalDate first = first();
        if (date.isBefore(first)) return 0;
        LocalDate from = first.plusDays(1);
        LocalDate to = date.plusDays(1);
        long tradingAfterFirst = weekdaysBetween(from, to) - holidays.stream()
            .filter(h -> !h.isBefore(from) && h.isBefore(to)
                && h.getDayOfWeek() != DayOfWeek.SATURDAY && h.getDayOfWeek() != DayOfWeek.SUNDAY)
            .count();
        return (int) Math.min(Integer.MAX_VALUE, 1 + tradingAfterFirst);
    }

    private LocalDate first() {
        if (firstDate == null) throw new IllegalStateException("the calendar has no first date yet; use startingOn");
        return firstDate;
    }

    /** Monday-to-Friday dates in [from, to). */
    private static long weekdaysBetween(LocalDate from, LocalDate to) {
        long days = ChronoUnit.DAYS.between(from, to);
        if (days <= 0) return 0;
        long weeks = days / 7;
        long count = weeks * 5;
        for (LocalDate date = from.plusDays(weeks * 7); date.isBefore(to); date = date.plusDays(1)) {
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY) count++;
        }
        return count;
    }
}
