package limitforge.core;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Set;

/**
 * Which calendar date each trading day is. Day 1 is {@code firstDate}; later days skip Saturdays,
 * Sundays and the listed holidays. The venue itself only counts days ({@link Venue#day()}); dates
 * are needed where the outside world sees them, such as FIX timestamps and expiry dates.
 *
 * @param firstDate the first trading day, or null for the date the venue starts (UTC)
 * @param holidays  dates without trading
 */
public record TradingCalendar(LocalDate firstDate, Set<LocalDate> holidays) {
    public static final TradingCalendar DEFAULT = new TradingCalendar(null, Set.of());

    public TradingCalendar {
        holidays = holidays == null ? Set.of() : Set.copyOf(holidays);
    }

    /** This calendar with its first date fixed: {@code today} if it had none. */
    public TradingCalendar startingOn(LocalDate today) {
        return firstDate != null ? this : new TradingCalendar(today, holidays);
    }

    /** Not a Saturday, Sunday or holiday. */
    public boolean isTradingDate(LocalDate date) {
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

    /** Whether {@code date} is the date of a trading day (rather than a weekend or holiday after one). */
    public boolean isDateOfItsDay(LocalDate date) {
        int day = day(date);
        return day >= 1 && (day == 1 ? date.equals(first()) : isTradingDate(date));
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
