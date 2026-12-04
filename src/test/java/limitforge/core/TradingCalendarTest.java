package limitforge.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TradingCalendarTest {
    private static final LocalDate FRI = LocalDate.of(2027, 1, 8);
    private static final LocalDate MON_HOLIDAY = LocalDate.of(2027, 1, 11);
    private final TradingCalendar calendar = new TradingCalendar(FRI, Set.of(MON_HOLIDAY));

    @Test
    void tradingDaysSkipWeekendsAndHolidays() {
        assertEquals(FRI, calendar.date(1));
        assertEquals(LocalDate.of(2027, 1, 12), calendar.date(2), "Saturday, Sunday and the Monday holiday are skipped");
        assertEquals(LocalDate.of(2027, 1, 15), calendar.date(5));
        assertEquals(LocalDate.of(2027, 1, 18), calendar.date(6));
    }

    @Test
    void aDateMapsToItsTradingDayOrTheLastOneBeforeIt() {
        assertEquals(0, calendar.day(FRI.minusDays(1)));
        assertEquals(1, calendar.day(FRI));
        assertEquals(1, calendar.day(FRI.plusDays(1)), "Saturday belongs to Friday");
        assertEquals(1, calendar.day(MON_HOLIDAY));
        assertEquals(2, calendar.day(LocalDate.of(2027, 1, 12)));
        assertTrue(calendar.isTradingDate(FRI));
        assertFalse(calendar.isTradingDate(MON_HOLIDAY));
        assertTrue(calendar.isTradingDate(LocalDate.of(2027, 1, 12)));
        for (int day = 1; day <= 400; day++) {
            assertEquals(day, calendar.day(calendar.date(day)), "day " + day);
            assertTrue(calendar.isTradingDate(calendar.date(day)));
        }
        // Far ahead: counted, not walked; about 261 weekdays a year.
        int far = calendar.day(LocalDate.of(9999, 12, 31));
        assertTrue(far > 2_000_000 && far < 2_100_000, Integer.toString(far));
    }

    @Test
    void aVenueStartedOnAWeekendOrHolidayTradesForTheNextTradingDate() {
        // A server started on a Saturday without a date, Monday being a holiday: day 1 is Tuesday.
        TradingCalendar saturday = new TradingCalendar(null, Set.of(LocalDate.of(2027, 1, 11)))
            .startingOn(LocalDate.of(2027, 1, 9));
        assertEquals(LocalDate.of(2027, 1, 12), saturday.firstDate());
        assertEquals(LocalDate.of(2027, 1, 13), saturday.date(2));
        assertEquals(LocalDate.of(2027, 1, 8), TradingCalendar.DEFAULT.startingOn(LocalDate.of(2027, 1, 8)).firstDate());
        assertThrows(IllegalStateException.class, () -> TradingCalendar.DEFAULT.date(1));
        assertThrows(IllegalArgumentException.class, () -> new TradingCalendar(LocalDate.of(2027, 1, 9), Set.of()),
            "day 1 is a trading date");
    }
}
