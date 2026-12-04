package limitforge.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InstrumentTest {
    private static BigDecimal d(String text) {
        return new BigDecimal(text);
    }

    /** Rule 612's two bands, and a third with a coarser tick. */
    private static final Instrument TABLE = Instrument.of("XYZ", "0.01", 1)
        .withTickTable(Map.of(d("0"), d("0.0001"), d("1.00"), d("0.01"), d("100"), d("0.05")));

    private static String plain(BigDecimal price) {
        return price.toPlainString();
    }

    @Test
    void theTickDependsOnTheBandAPriceIsIn() {
        assertEquals("0.0001", plain(TABLE.tickAt(d("0.5"))));
        assertEquals("0.01", plain(TABLE.tickAt(d("1.00"))));
        assertEquals("0.01", plain(TABLE.tickAt(d("99.99"))));
        assertEquals("0.05", plain(TABLE.tickAt(d("100"))));
        assertTrue(TABLE.isOnTick(d("0.9999")));
        assertFalse(TABLE.isOnTick(d("1.005")));
        assertFalse(TABLE.isOnTick(d("100.01")));
        assertTrue(TABLE.isOnTick(d("100.05")));
        assertEquals("1.00", plain(TABLE.normalise(d("1"))));
        assertEquals("0.5000", plain(TABLE.normalise(d("0.5"))));
        assertEquals(4, TABLE.priceScale());
        assertEquals("0.0001", plain(TABLE.tickSize()));
    }

    @Test
    void steppingCrossesBandsWithTheTickOfTheBandItLandsIn() {
        assertEquals("1.00", plain(TABLE.tickAbove(d("0.9999"))));
        assertEquals("0.9999", plain(TABLE.tickBelow(d("1.00"))));
        assertEquals("1.01", plain(TABLE.tickAbove(d("1.00"))));
        assertEquals("100.00", plain(TABLE.tickAbove(d("99.99"))));
        assertEquals("99.99", plain(TABLE.tickBelow(d("100"))));
        assertEquals("100.05", plain(TABLE.tickAbove(d("100"))));
        // From between ticks: the next one on the grid.
        assertEquals("1.00", plain(TABLE.tickAbove(d("0.99995"))));
        assertEquals("1.01", plain(TABLE.tickAbove(d("1.005"))));
        assertEquals("1.00", plain(TABLE.tickBelow(d("1.005"))));
        assertEquals("1.00", plain(TABLE.step(d("0.9998"), 2)));
        assertEquals("0.9998", plain(TABLE.step(d("1.00"), -2)));
        assertEquals("0.0003", plain(TABLE.step(BigDecimal.ZERO, 3)));
        assertEquals("1.01", plain(TABLE.roundToTick(d("1.005"))));
        assertEquals("1.00", plain(TABLE.roundToTick(d("1.0049"))));
        assertEquals("1.00", plain(TABLE.roundToTick(d("0.99995"))));
        assertEquals("0.9999", plain(TABLE.floorToTick(d("0.99995"))));
    }

    @Test
    void aSingleTickBehavesAsBefore() {
        Instrument one = Instrument.of("ABC", "0.05", 1);
        assertEquals("20.05", plain(one.tickAbove(d("20.00"))));
        assertEquals("19.95", plain(one.tickBelow(d("20.00"))));
        assertEquals("20.05", plain(one.tickAbove(d("20.01"))));
        assertEquals("0.05", one.tickText());
        assertEquals("0.05", one.tickTextAt(d("20.00")));
        assertEquals(2, one.priceScale());
    }

    @Test
    void messagesNameTheBands() {
        assertEquals("0.0001 from 0, 0.01 from 1, 0.05 from 100", TABLE.tickText());
        assertEquals("0.01 at 1.005", TABLE.tickTextAt(d("1.005")));
    }

    @Test
    void aTableMustCoverEveryPriceWithoutGaps() {
        Instrument base = Instrument.of("XYZ", "0.01", 1);
        IllegalArgumentException noZero = assertThrows(IllegalArgumentException.class,
            () -> base.withTickTable(Map.of(d("1"), d("0.01"))));
        assertTrue(noZero.getMessage().contains("must start at 0"), noZero.getMessage());
        // 1.005 is on neither the band's own tick nor the one below's: there would be no price to step to.
        IllegalArgumentException offGrid = assertThrows(IllegalArgumentException.class,
            () -> base.withTickTable(Map.of(d("0"), d("0.01"), d("1.005"), d("0.005"))));
        assertTrue(offGrid.getMessage().contains("must start on its own tick"), offGrid.getMessage());
        assertThrows(IllegalArgumentException.class, () -> base.withTickTable(Map.of(d("0"), d("0"))));
        assertThrows(IllegalArgumentException.class,
            () -> new Instrument("XYZ", d("0.01"), 1, null, null, null, null, null, null,
                new java.util.TreeMap<>(Map.of(d("0"), d("0.0001")))));
        // The reference price must be on the tick of its own band.
        IllegalArgumentException reference = assertThrows(IllegalArgumentException.class,
            () -> TABLE.withReferencePrice("1.005"));
        assertTrue(reference.getMessage().contains("tick 0.01 at that price"), reference.getMessage());
        assertEquals("0.9995", plain(TABLE.withReferencePrice("0.9995").referencePrice()));
        // 1 and 1.00 start the same band: refused, not merged with whichever comes last.
        Map<BigDecimal, BigDecimal> twice = new java.util.LinkedHashMap<>();
        twice.put(d("0"), d("0.0001"));
        twice.put(d("1"), d("0.01"));
        twice.put(d("1.00"), d("0.05"));
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class, () -> base.withTickTable(twice));
        assertTrue(duplicate.getMessage().contains("two tick bands start at 1"), duplicate.getMessage());
        Map<BigDecimal, BigDecimal> nullStart = new java.util.HashMap<>();
        nullStart.put(null, d("0.01"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> base.withTickTable(nullStart)).getMessage()
            .contains("each tick band needs"));
    }

    @Test
    void tablesWrittenWithOtherDecimalsAreEqual() {
        Instrument a = Instrument.of("XYZ", "0.01", 1).withTickTable(Map.of(d("0"), d("0.0001"), d("1"), d("0.01")));
        Instrument b = Instrument.of("XYZ", "0.01", 1).withTickTable(Map.of(d("0.00"), d("0.00010"), d("1.00"), d("0.010")));
        assertEquals(a, b);
        assertEquals("0.0001 from 0, 0.01 from 1", b.tickText());
    }
}
