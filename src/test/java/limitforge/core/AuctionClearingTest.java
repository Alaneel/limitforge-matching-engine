package limitforge.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The order books in these tests are the worked examples of Deutsche Börse's
 * "T7 Release 14.1 Market Model for the Trading Venue Xetra", section 11.1.2 (tick size 1).
 */
class AuctionClearingTest {
    private static final BigDecimal TICK = BigDecimal.ONE;

    @Test
    void example1HighestExecutableVolumeAtExactlyOneLimit() {
        var result = determine(book("B 200@202", "B 200@201", "B 300@200", "S 100@200", "S 200@198", "S 400@197"), null);
        assertPrice("200", AuctionRule.MAX_VOLUME, result);
        assertEquals(700, result.volume());
        assertEquals(0, result.surplus());
    }

    /**
     * Surplus on both sides: §11.1.1 narrows the tie range to "the lowest limit with an ask surplus or
     * the highest limit with a bid surplus" before the reference price decides. Here every price
     * from 95 to 105 executes 50 with surplus 30, but only 100 (bid surplus) and 101 (ask surplus)
     * remain, so a reference of 103 gives 101, not 103.
     */
    @Test
    void mixedSurplusNarrowsToTheInnerLimitsBeforeTheReferenceDecides() {
        List<String> orders = book("B 50@105", "B 30@100", "S 50@95", "S 30@101");
        assertPrice("101", AuctionRule.REFERENCE_PRICE, determine(orders, "103"));
        assertPrice("100", AuctionRule.REFERENCE_PRICE, determine(orders, "90"));
        assertPrice("100", AuctionRule.REFERENCE_PRICE, determine(orders, "100"));
        assertPrice("101", AuctionRule.REFERENCE_PRICE, determine(orders, "101"));
        assertEquals(50, determine(orders, "103").volume());
    }

    @Test
    void example2aBuySurplusEverywhereTakesTheHighestLimit() {
        var result = determine(book("B 400@202", "B 200@201", "S 300@199", "S 200@198"), null);
        assertPrice("201", AuctionRule.SURPLUS_SIDE, result);
        assertEquals(500, result.volume());
        assertEquals(100, result.surplus());
        assertEquals(Side.BUY, result.surplusSide());
    }

    @Test
    void example2bMarketBuySurplusLetsTheReferencePriceDecide() {
        List<String> orders = book("B 500@MKT", "S 300@199");
        assertPrice("199", AuctionRule.REFERENCE_PRICE, determine(orders, "198"));
        assertPrice("199", AuctionRule.REFERENCE_PRICE, determine(orders, "199"));
        assertPrice("205", AuctionRule.REFERENCE_PRICE, determine(orders, "205"));
    }

    @Test
    void example3aSellSurplusEverywhereTakesTheLowestLimit() {
        var result = determine(book("B 300@202", "B 200@201", "S 400@199", "S 200@198"), null);
        assertPrice("199", AuctionRule.SURPLUS_SIDE, result);
        assertEquals(Side.SELL, result.surplusSide());
    }

    @Test
    void example3bMarketSellSurplusLetsTheReferencePriceDecide() {
        List<String> orders = book("B 300@202", "S 500@MKT");
        assertPrice("202", AuctionRule.REFERENCE_PRICE, determine(orders, "202"));
        assertPrice("202", AuctionRule.REFERENCE_PRICE, determine(orders, "210"));
        assertPrice("201", AuctionRule.REFERENCE_PRICE, determine(orders, "201"));
    }

    @Test
    void example4SurplusOnBothSidesUsesTheLimitNearestTheReference() {
        List<String> orders = book("B 100@MKT", "B 100@199", "S 100@MKT", "S 100@200");
        assertPrice("200", AuctionRule.REFERENCE_PRICE, determine(orders, "200"));
        assertPrice("200", AuctionRule.REFERENCE_PRICE, determine(orders, "230"));
        assertPrice("199", AuctionRule.REFERENCE_PRICE, determine(orders, "199"));
        assertPrice("199", AuctionRule.REFERENCE_PRICE, determine(orders, "150"));
    }

    @Test
    void example5NoSurplusTakesTheReferencePriceWithinTheRange() {
        List<String> orders = book("B 100@201", "S 100@199");
        assertPrice("200", AuctionRule.REFERENCE_PRICE, determine(orders, "200"));
        assertPrice("201", AuctionRule.REFERENCE_PRICE, determine(orders, "201"));
        assertPrice("201", AuctionRule.REFERENCE_PRICE, determine(orders, "300"));
        assertPrice("199", AuctionRule.REFERENCE_PRICE, determine(orders, "199"));
    }

    @Test
    void example6OnlyMarketOrdersTradeAtTheReferencePrice() {
        var result = determine(book("B 900@MKT", "S 800@MKT"), "200");
        assertPrice("200", AuctionRule.REFERENCE_PRICE, result);
        assertEquals(800, result.volume());
        assertEquals(100, result.surplus());
    }

    @Test
    void example6WithoutAReferencePriceHasNoAuctionPrice() {
        var result = determine(book("B 900@MKT", "S 800@MKT"), null);
        assertNull(result.price());
        assertEquals(AuctionRule.NO_REFERENCE, result.rule());
    }

    @Test
    void example7NoExecutableOrdersMeansNoPrice() {
        var result = determine(book("S 80@201", "B 80@200", "B 80@199"), "200");
        assertNull(result.price());
        assertEquals(AuctionRule.NO_CROSS, result.rule());
    }

    @Test
    void pricesBetweenLimitsAreCandidatesWhenTheTickAllowsThem() {
        // Example 4's book with a 0.5 tick: 199.5 executes the same volume with no surplus.
        var result = determineWithTick(book("B 100@MKT", "B 100@199", "S 100@MKT", "S 100@200"), null, "0.5");
        assertPrice("199.5", AuctionRule.MIN_SURPLUS, result);
        assertEquals(0, result.surplus());
    }

    @Test
    void candidateTableCoversEveryPriceRange() {
        var result = determine(book("B 400@202", "B 200@201", "S 300@199", "S 200@198"), null);
        // …–197, 198, 199, 200 (gap), 201, 202, 203–…
        assertEquals(7, result.candidates().size());
        AuctionCandidate gap = result.candidates().get(3);
        assertEquals(new BigDecimal("200"), gap.low());
        assertEquals(new BigDecimal("200"), gap.high());
        assertEquals(600, gap.buyQty());
        assertEquals(500, gap.sellQty());
    }

    private static void assertPrice(String expected, AuctionRule rule, AuctionClearing.Result result) {
        assertEquals(0, new BigDecimal(expected).compareTo(result.price()),
            () -> "price: " + result.price() + " — " + result.explanation());
        assertEquals(rule, result.rule(), result::explanation);
    }

    private static AuctionClearing.Result determine(List<String> orders, String reference) {
        return determineWithTick(orders, reference, TICK.toPlainString());
    }

    private static AuctionClearing.Result determineWithTick(List<String> orders, String reference, String tick) {
        List<String> buys = new ArrayList<>();
        List<String> sells = new ArrayList<>();
        for (String order : orders) (order.startsWith("B") ? buys : sells).add(order);
        return AuctionClearing.determine(interests(buys), interests(sells),
            reference == null ? null : new BigDecimal(reference), new BigDecimal(tick));
    }

    private static List<String> book(String... orders) {
        return List.of(orders);
    }

    @Test
    void withATickTableTheCandidatesFollowEachBandsTick() {
        Instrument table = Instrument.of("XYZ", "0.01", 1)
            .withTickTable(java.util.Map.of(new BigDecimal("0"), new BigDecimal("0.0001"), new BigDecimal("1"), new BigDecimal("0.01")));
        List<String> orders = book("B 100@1.01", "S 100@0.9998");
        var result = AuctionClearing.determine(interests(List.of("B 100@1.01")), interests(List.of("S 100@0.9998")),
            new BigDecimal("1.004"), table.grid());
        // The gap between the limits runs from one 0.0001 tick above 0.9998 to one 0.01 tick below 1.01.
        List<String> labels = result.candidates().stream().map(AuctionCandidate::label).toList();
        assertEquals(List.of("…–0.9997", "0.9998", "0.9999–1.00", "1.01", "1.02–…"), labels, orders.toString());
        // No surplus anywhere: the reference decides, rounded to the 0.01 tick at its price.
        assertPrice("1.00", AuctionRule.REFERENCE_PRICE, result);
    }

    /** "B 200@202" or "S 500@MKT". */
    private static List<AuctionClearing.Interest> interests(List<String> orders) {
        List<AuctionClearing.Interest> out = new ArrayList<>();
        for (String order : orders) {
            String[] parts = order.substring(2).split("@");
            BigDecimal price = parts[1].equals("MKT") ? null : new BigDecimal(parts[1]);
            out.add(new AuctionClearing.Interest(price, Long.parseLong(parts[0])));
        }
        return out;
    }
}
