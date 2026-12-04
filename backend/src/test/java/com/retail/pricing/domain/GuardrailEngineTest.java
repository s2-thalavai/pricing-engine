package com.retail.pricing.domain;

import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.guardrail.GuardrailEngine;
import com.retail.pricing.domain.guardrail.GuardrailTypes.Check;
import com.retail.pricing.domain.guardrail.GuardrailTypes.CheckResult;
import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineInput;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineOutcome;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.Result;
import com.retail.pricing.domain.guardrail.GuardrailTypes.ScopeType;
import com.retail.pricing.domain.guardrail.PolicyResolver;
import com.retail.pricing.domain.guardrail.PriceEnding;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.workflow.ApprovalMatrix;
import com.retail.pricing.domain.workflow.CrStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AC-04, AC-05, BR-08, BR-10, BR-12 and the CR state machine. */
class GuardrailEngineTest {

    private static final Instant NOW = Instant.parse("2026-11-27T10:00:00Z");
    private static final Instant FROM = Instant.parse("2026-11-30T18:30:00Z");

    private final GuardrailEngine engine = new GuardrailEngine();
    private final PolicyResolver policies = new PolicyResolver(List.of(
            policy(PolicyType.MRP_CEILING, ScopeType.COUNTRY, "IN", Map.of()),
            policy(PolicyType.MIN_MARGIN, ScopeType.CATEGORY, "GROCERY", Map.of("minPct", "8")),
            policy(PolicyType.MIN_MARGIN, ScopeType.CATEGORY, "HOME/HOME-CARE", Map.of("minPct", "12")),
            policy(PolicyType.MAX_CHANGE, ScopeType.GLOBAL, null, Map.of("warnPct", "20", "blockPct", "50")),
            policy(PolicyType.COMPETITOR_INDEX, ScopeType.GLOBAL, null, Map.of("low", "95", "high", "105")),
            policy(PolicyType.PRICE_ENDING, ScopeType.COUNTRY, "IN", Map.of("style", "WHOLE", "minAmount", "100"))));

    private static GuardrailPolicy policy(PolicyType t, ScopeType s, String v, Map<String, Object> p) {
        return new GuardrailPolicy(1L, t, s, v, p, "BLOCK", Instant.parse("2026-01-01T00:00:00Z"), "system");
    }

    private static final PriceListInfo PL = new PriceListInfo(1, "IN-STORE-SOUTH", "Store South", ListType.LIST, "INR", "STORE", "IN-SOUTH-Z1", "IN", 100, "ACTIVE");

    private LineOutcome run(String sku, String category, String mrp, String amount, String cost, String current, String comp, String reason) {
        ItemInfo item = new ItemInfo(sku, sku, "EA", category, true, Map.of("IN", new BigDecimal(mrp)), Map.of());
        return engine.validate(new LineInput(1, "IN-STORE-SOUTH", sku, "EA", new BigDecimal(amount), FROM, null, false, null, reason,
                PL, item, true, cost == null ? null : new BigDecimal(cost), current == null ? null : new BigDecimal(current),
                comp == null ? null : new BigDecimal(comp), false, false, false, false, NOW), policies);
    }

    private static CheckResult find(LineOutcome o, Check c) {
        return o.checks().stream().filter(x -> x.check() == c).findFirst().orElseThrow();
    }

    @Test
    void ac04_mrpExceededBlocks() {
        var o = run("100112", "GROCERY/STAPLES", "299", "305.00", "230", "265", null, "COST_CHANGE");
        assertEquals(Result.BLOCK, o.worst());
        assertEquals("MRP_EXCEEDED", find(o, Check.MRP).code());
    }

    @Test
    void ac05_marginBelowFloorBlocks_butWarnsForMarkdown() {
        var o = run("100245", "HOME/HOME-CARE", "520", "459.00", "420", "499", null, "COMPETITIVE");
        assertEquals("MARGIN_BELOW_FLOOR", find(o, Check.MIN_MARGIN).code());
        assertEquals(Result.BLOCK, find(o, Check.MIN_MARGIN).result());
        assertTrue(find(o, Check.MIN_MARGIN).message().contains("470.40"));
        var md = run("100245", "HOME/HOME-CARE", "520", "459.00", "420", "499", null, "MARKDOWN");
        assertEquals(Result.WARN, find(md, Check.MIN_MARGIN).result());
    }

    @Test
    void screenExample_line2_competitorIndexWarn() {
        var o = run("100310", "HOME/HOME-CARE/SURFACE", "1350", "1349.00", "960", "1290", "1256", "COST_CHANGE");
        assertEquals(Result.WARN, o.worst());
        assertEquals("INDEX_OUT_OF_BAND", find(o, Check.COMPETITOR_INDEX).code());
        assertTrue(find(o, Check.COMPETITOR_INDEX).message().contains("107.4"));
        assertEquals(new BigDecimal("4.57"), o.changePct());
        assertEquals(new BigDecimal("28.84"), o.marginPct());
    }

    @Test
    void br08_maxChangeWarnAndBlock() {
        assertEquals("CHANGE_EXCEEDS_WARN", find(run("A", "GROCERY", "9999", "130", "50", "100", null, "COMPETITIVE"), Check.MAX_CHANGE).code());
        assertEquals("CHANGE_EXCEEDS_BLOCK", find(run("A", "GROCERY", "9999", "160", "50", "100", null, "COMPETITIVE"), Check.MAX_CHANGE).code());
        assertEquals(Result.PASS, run("A", "GROCERY", "9999", "519", "380", "499", "505", "COST_CHANGE").worst());
    }

    @Test
    void schemaChecks() {
        ItemInfo item = new ItemInfo("A", "A", "EA", "GROCERY", true, Map.of(), Map.of());
        var past = engine.validate(new LineInput(1, "IN-STORE-SOUTH", "A", "EA", new BigDecimal("10"), NOW, null, false, null, "COMPETITIVE",
                PL, item, true, null, null, null, false, false, false, false, NOW), policies);
        assertEquals("EFFECTIVE_IN_PAST", past.checks().get(0).code());
        var unknownSku = engine.validate(new LineInput(1, "IN-STORE-SOUTH", "A", "EA", new BigDecimal("10"), FROM, null, false, null, "COMPETITIVE",
                PL, null, true, null, null, null, false, false, false, false, NOW), policies);
        assertTrue(unknownSku.checks().stream().anyMatch(c -> "SKU_UNKNOWN".equals(c.code())));
        var overlap = engine.validate(new LineInput(1, "IN-STORE-SOUTH", "A", "EA", new BigDecimal("10"), FROM, null, false, null, "COMPETITIVE",
                PL, item, true, null, null, null, true, false, false, false, NOW), policies);
        assertEquals("PERIOD_OVERLAP", find(overlap, Check.OVERLAP).code());
    }

    @Test
    void priceEndingSuggestions() {
        assertEquals(new BigDecimal("459.00"), PriceEnding.apply(new BigDecimal("459.08"), "WHOLE", new BigDecimal("100")));
        assertEquals(new BigDecimal("99.50"), PriceEnding.apply(new BigDecimal("99.50"), "WHOLE", new BigDecimal("100")));
        assertEquals(new BigDecimal("459.00"), PriceEnding.apply(new BigDecimal("452.30"), "END_9", null));
        assertEquals(new BigDecimal("19.99"), PriceEnding.apply(new BigDecimal("20.10"), "DOT_99", null));
    }

    @Test
    void br12_approvalMatrix() {
        var m = ApprovalMatrix.defaults();
        assertEquals(List.of(), m.requiredGroups(3, new BigDecimal("4.6"), 0, false));
        assertEquals(List.of(ApprovalMatrix.PRICING_MANAGER), m.requiredGroups(2, new BigDecimal("4.6"), 1, false));
        assertEquals(List.of(ApprovalMatrix.PRICING_MANAGER), m.requiredGroups(412, new BigDecimal("12"), 6, false));
        assertEquals(List.of(ApprovalMatrix.PRICING_MANAGER, ApprovalMatrix.FINANCE_CONTROLLER), m.requiredGroups(20_000, new BigDecimal("30"), 0, false));
        assertEquals(2, m.requiredGroups(1, BigDecimal.ONE, 0, true).size());
    }

    @Test
    void crStateMachine() {
        assertTrue(CrStatus.DRAFT.canTransitionTo(CrStatus.SUBMITTED));
        assertTrue(CrStatus.DRAFT.canTransitionTo(CrStatus.SCHEDULED)); // auto-approve
        assertFalse(CrStatus.DRAFT.canTransitionTo(CrStatus.APPROVED));
        var ex = assertThrows(DomainException.class, () -> CrStatus.DRAFT.requireTransition(CrStatus.APPROVED));
        assertEquals("INVALID_STATE_TRANSITION", ex.code());
        assertTrue(CrStatus.PUBLISHED.canTransitionTo(CrStatus.ROLLED_BACK));
    }
}
