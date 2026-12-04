package com.retail.pricing.domain;

import com.retail.pricing.domain.Enums.Channel;
import com.retail.pricing.domain.Enums.ContractMethod;
import com.retail.pricing.domain.Enums.LineStatus;
import com.retail.pricing.domain.Enums.Outcome;
import com.retail.pricing.domain.Enums.PriceSource;
import com.retail.pricing.domain.Enums.TierMode;
import com.retail.pricing.domain.model.Model.Tier;
import com.retail.pricing.domain.resolution.PriceResolver;
import com.retail.pricing.domain.resolution.ResolutionTypes.PriceLineRequest;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolveContext;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolvedLine;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FRD §10 acceptance criteria for resolution (AC-01, AC-02, AC-03, AC-10) plus BR-16/BR-17 edge cases. */
class PriceResolverTest {

    private static final Instant NOW = Instant.parse("2026-11-28T07:00:00Z");
    private static final Instant END = Instant.parse("2027-01-01T00:00:00Z");

    private ResolvedLine resolve(InMemoryPriceBook book, String zone, Channel ch, String account, String sku, String qty, Instant asOf) {
        return new PriceResolver(book).resolve(new ResolveContext(zone, ch, account, asOf, true),
                List.of(new PriceLineRequest("1", sku, null, new BigDecimal(qty)))).get(0);
    }

    private static Tier tier(int min, String amount) {
        return new Tier(BigDecimal.valueOf(min), new BigDecimal(amount), null);
    }

    @Test
    void ac01_contractPercentOffBeatsVolumeTier() {
        var book = new InMemoryPriceBook().item("100245", "HOME/HOME-CARE/LAUNDRY", "520")
                .list("100245", "IN-SOUTH-Z1", "B2B", "499.00")
                .tiers("100245", TierMode.VOLUME, List.of(tier(1, "499.00"), tier(10, "469.00"), tier(50, "449.00")))
                .contract("B2B-00042", "CT-2026-0042", null, "HOME/HOME-CARE", ContractMethod.DISCOUNT_OFF_LIST, "8", "440.00", false, InMemoryPriceBook.T0, END);
        var line = resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-00042", "100245", "12", NOW);
        assertEquals(LineStatus.OK, line.status());
        assertEquals(PriceSource.CONTRACT, line.priceSource());
        assertEquals(Money.of("459.08", "INR"), line.unitPrice());
        assertEquals(Money.of("5508.96", "INR"), line.extendedPrice());
        assertEquals(Money.of("499.00", "INR"), line.basePrice());
        assertEquals("CT-2026-0042", line.contractId());
        assertEquals(3, line.explain().size());
        assertEquals(Outcome.LOST_HIGHER, line.explain().get(1).outcome());
        assertTrue(line.trace().stream().anyMatch(t -> t.contains("499.00 × (1 − 0.08) = 459.0800")), line.trace().toString());
    }

    @Test
    void ac02_exclusiveContractWinsOverLowerPromo() {
        var book = new InMemoryPriceBook().item("100245", "HOME/HOME-CARE", "520")
                .list("100245", "IN-SOUTH-Z1", "B2B", "499.00")
                .promo("100245", "IN-SOUTH-Z1", "B2B", "449.00", InMemoryPriceBook.T0, END)
                .contract("B2B-00042", "CT-X", "100245", null, ContractMethod.FIXED, "480.00", null, true, InMemoryPriceBook.T0, END);
        var line = resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-00042", "100245", "1", NOW);
        assertEquals(Money.of("480.00", "INR"), line.unitPrice());
        assertEquals(PriceSource.CONTRACT, line.priceSource());
        assertTrue(line.explain().stream().anyMatch(c -> c.source() == PriceSource.PROMO && c.outcome() == Outcome.EXCLUSIVE_OVERRIDE));
    }

    @Test
    void ac03_graduatedTiersPriceEachBand() {
        var book = new InMemoryPriceBook().item("X1", "GROCERY", null)
                .list("X1", "IN-SOUTH-Z1", "B2B", "10.00")
                .tiers("X1", TierMode.GRADUATED, List.of(tier(1, "10.00"), tier(10, "9.00")));
        var line = resolve(book, "IN-SOUTH-Z1", Channel.B2B, null, "X1", "12", NOW);
        assertEquals(PriceSource.TIER, line.priceSource());
        assertEquals(Money.of("117.00", "INR"), line.extendedPrice());
        assertEquals(Money.of("9.75", "INR"), line.unitPrice());
    }

    @Test
    void contractFloorApplies() {
        var book = new InMemoryPriceBook().item("A", "HOME/HOME-CARE", null)
                .list("A", "IN-SOUTH-Z1", "B2B", "460.00")
                .contract("B2B-1", "CT-F", null, "HOME", ContractMethod.DISCOUNT_OFF_LIST, "10", "440.00", false, InMemoryPriceBook.T0, END);
        var line = resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", NOW);
        assertEquals(Money.of("440.00", "INR"), line.unitPrice()); // 414 raised to floor 440
    }

    @Test
    void skuContractLineBeatsCategoryLine_andDeepestCategoryWins() {
        var book = new InMemoryPriceBook().item("A", "HOME/HOME-CARE/SURFACE", null).item("B", "HOME/HOME-CARE/LAUNDRY", null)
                .list("A", "IN-SOUTH-Z1", "B2B", "1290.00").list("B", "IN-SOUTH-Z1", "B2B", "100.00")
                .contract("B2B-1", "CT-1", null, "HOME", ContractMethod.DISCOUNT_OFF_LIST, "20", null, false, InMemoryPriceBook.T0, END)
                .contract("B2B-1", "CT-1", null, "HOME/HOME-CARE", ContractMethod.DISCOUNT_OFF_LIST, "5", null, false, InMemoryPriceBook.T0, END)
                .contract("B2B-1", "CT-1", "A", null, ContractMethod.FIXED, "1150.00", null, false, InMemoryPriceBook.T0, END);
        assertEquals(Money.of("1150.00", "INR"), resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "4", NOW).unitPrice());
        // deepest category (HOME/HOME-CARE 5%) is chosen even though HOME 20% would be cheaper
        assertEquals(Money.of("95.00", "INR"), resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "B", "1", NOW).unitPrice());
    }

    @Test
    void br17_contractStopsAtItsExpiryMidPromotion() {
        Instant contractEnd = Instant.parse("2026-11-20T00:00:00Z");
        var book = new InMemoryPriceBook().item("A", "HOME", null)
                .list("A", "IN-SOUTH-Z1", "B2B", "500.00")
                .promo("A", "IN-SOUTH-Z1", "ALL", "470.00", InMemoryPriceBook.T0, END)
                .contract("B2B-1", "CT-1", "A", null, ContractMethod.FIXED, "450.00", null, false, InMemoryPriceBook.T0, contractEnd);
        assertEquals(PriceSource.CONTRACT, resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", Instant.parse("2026-11-19T10:00:00Z")).priceSource());
        var after = resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", NOW);
        assertEquals(PriceSource.PROMO, after.priceSource());
        assertEquals(Money.of("470.00", "INR"), after.unitPrice());
    }

    @Test
    void zoneSpecificListBeatsNational_andChannelFallsBackToAll() {
        var book = new InMemoryPriceBook().item("A", "GROCERY", null)
                .nationalList("A", "STORE", "120.00")
                .list("A", "IN-SOUTH-Z1", "ALL", "110.00");
        var line = resolve(book, "IN-SOUTH-Z1", Channel.STORE, null, "A", "1", NOW);
        assertEquals(Money.of("110.00", "INR"), line.unitPrice()); // zone match outranks channel match
    }

    @Test
    void br16_noPriceAndUnknownSku() {
        var book = new InMemoryPriceBook().item("A", "GROCERY", null);
        assertEquals(LineStatus.PRICE_NOT_FOUND, resolve(book, "IN-SOUTH-Z1", Channel.STORE, null, "A", "1", NOW).status());
        var unknown = resolve(book, "IN-SOUTH-Z1", Channel.STORE, null, "ZZZ", "1", NOW);
        assertEquals(LineStatus.SKU_UNKNOWN, unknown.status());
        assertEquals(null, unknown.unitPrice());
    }

    @Test
    void unknownAccountWarns() {
        var book = new InMemoryPriceBook().item("A", "GROCERY", null).list("A", "IN-SOUTH-Z1", "B2B", "10.00");
        var line = resolve(book, "IN-SOUTH-Z1", Channel.B2B, "XYZ", "A", "1", NOW);
        assertTrue(line.warnings().contains("ACCOUNT_UNKNOWN"));
        assertEquals(PriceSource.LIST, line.priceSource());
    }

    @Test
    void tieBreakPrefersContractThenPromo() {
        var book = new InMemoryPriceBook().item("A", "GROCERY", null)
                .list("A", "IN-SOUTH-Z1", "B2B", "100.00")
                .promo("A", "IN-SOUTH-Z1", "B2B", "90.00", InMemoryPriceBook.T0, END)
                .contract("B2B-1", "CT-1", "A", null, ContractMethod.FIXED, "90.00", null, false, InMemoryPriceBook.T0, END);
        assertEquals(PriceSource.CONTRACT, resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", NOW).priceSource());
    }

    @Test
    void ac10_omnibusLowestPriorIsReportedForEuPromo() {
        var book = new InMemoryPriceBook().item("400100", "APPAREL", null).lowestPrior("44.99");
        // DE zone list + promo in EUR
        book.list("400100", "DE-Z1", "ALL", "49.99").promo("400100", "DE-Z1", "ALL", "39.99", Instant.parse("2026-11-28T00:00:00Z"), END);
        var line = resolve(book, "DE-Z1", Channel.ECOM, null, "400100", "1", Instant.parse("2026-12-01T00:00:00Z"));
        assertEquals(Money.of("39.99", "EUR"), line.unitPrice());
        assertNotNull(line.lowestPrior30d());
        assertEquals(Money.of("44.99", "EUR"), line.lowestPrior30d());
    }

    @Test
    void costPlusContract() {
        var book = new InMemoryPriceBook().item("A", "GROCERY/STAPLES", null).list("A", "IN-SOUTH-Z1", "B2B", "300.00").cost("A", "230.00")
                .contract("B2B-1", "CT-1", null, "GROCERY/STAPLES", ContractMethod.COST_PLUS, "15", null, false, InMemoryPriceBook.T0, END);
        assertEquals(Money.of("264.50", "INR"), resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", NOW).unitPrice());
    }

    @Test
    void halfUpRoundingToMinorUnit() {
        var book = new InMemoryPriceBook().item("A", "GROCERY", null).list("A", "IN-SOUTH-Z1", "B2B", "10.01")
                .contract("B2B-1", "CT-1", "A", null, ContractMethod.DISCOUNT_OFF_LIST, "50", null, false, InMemoryPriceBook.T0, END);
        assertEquals(Money.of("5.01", "INR"), resolve(book, "IN-SOUTH-Z1", Channel.B2B, "B2B-1", "A", "1", NOW).unitPrice()); // 5.005 → 5.01
    }
}
