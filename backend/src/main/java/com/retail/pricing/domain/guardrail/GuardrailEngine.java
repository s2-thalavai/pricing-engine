package com.retail.pricing.domain.guardrail;

import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.Enums.Uom;
import com.retail.pricing.domain.guardrail.GuardrailTypes.Check;
import com.retail.pricing.domain.guardrail.GuardrailTypes.CheckResult;
import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineInput;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineOutcome;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.Result;
import com.retail.pricing.domain.model.Model.Tier;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * FR-030 validation pipeline: schema → reference → overlap → MRP ceiling → min margin → max change → MAP →
 * competitor index → price ending. Each check yields PASS / WARN / BLOCK with a code (FRD §5.2).
 * If schema or reference checks block, later checks are not evaluated (they would have no valid input).
 */
public class GuardrailEngine {

    private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999.9999");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Set<String> MARKDOWN_REASONS = Set.of("MARKDOWN", "CLEARANCE");
    private static final Set<String> UOMS = Set.of(java.util.Arrays.stream(Uom.values()).map(Enum::name).toArray(String[]::new));

    public LineOutcome validate(LineInput in, PolicyResolver policies) {
        List<CheckResult> out = new ArrayList<>();

        // 1. schema
        List<CheckResult> schema = schema(in);
        out.addAll(schema);
        if (schema.stream().anyMatch(c -> c.result() == Result.BLOCK)) return finish(out, null, null);

        // 2. reference data
        List<CheckResult> ref = new ArrayList<>();
        if (in.priceList() == null) ref.add(block(Check.REFERENCE, "PL_NOT_FOUND", "Price list " + in.priceListCode() + " does not exist"));
        else if (!"ACTIVE".equals(in.priceList().status())) ref.add(block(Check.REFERENCE, "PL_NOT_FOUND", "Price list " + in.priceListCode() + " is " + in.priceList().status()));
        else if (in.priceList().type() == ListType.CONTRACT) ref.add(block(Check.REFERENCE, "PL_NOT_FOUND", "Contract prices are authored on the contract, not in a change request"));
        if (in.item() == null) ref.add(block(Check.REFERENCE, "SKU_UNKNOWN", "SKU " + in.sku() + " is not in the item projection"));
        if (ref.isEmpty() && !in.inUserScope()) ref.add(block(Check.REFERENCE, "SCOPE_DENIED", "Outside your country/category data scope"));
        if (ref.isEmpty()) ref.add(CheckResult.pass(Check.REFERENCE, "price list and item found"));
        out.addAll(ref);
        if (ref.stream().anyMatch(c -> c.result() == Result.BLOCK)) return finish(out, null, null);

        String country = in.priceList().country();
        String cat = in.item().categoryPath();
        BigDecimal amount = in.amount();
        BigDecimal changePct = in.currentAmount() == null || in.currentAmount().signum() == 0 ? null
                : amount.subtract(in.currentAmount()).multiply(HUNDRED).divide(in.currentAmount(), 2, RoundingMode.HALF_UP);
        BigDecimal marginPct = in.cost() == null ? null
                : amount.subtract(in.cost()).multiply(HUNDRED).divide(amount, 2, RoundingMode.HALF_UP);

        // 3. overlap (BR-01). Open-ended current prices are auto-truncated (FR-012) so they are not overlaps.
        if (in.overlapsExisting()) out.add(block(Check.OVERLAP, "PERIOD_OVERLAP", "Overlaps a scheduled/active price of the same list, SKU and UoM"));
        else if (in.overlapsInRequest()) out.add(block(Check.OVERLAP, "PERIOD_OVERLAP", "Overlaps another line in this change request"));
        else out.add(CheckResult.pass(Check.OVERLAP, "no overlap"));

        // 4. MRP ceiling (BR-06) — applies in rollback mode too
        Optional<GuardrailPolicy> mrpPolicy = policies.effective(PolicyType.MRP_CEILING, country, cat, in.sku(), in.now());
        BigDecimal mrp = in.item().mrp(country);
        if (mrpPolicy.isPresent() && mrp != null) {
            BigDecimal maxTier = in.tiers() == null ? amount : in.tiers().stream().map(t -> t.unitAmount(amount)).reduce(amount, BigDecimal::max);
            if (maxTier.compareTo(mrp) > 0) out.add(block(Check.MRP, "MRP_EXCEEDED", money(maxTier) + " exceeds MRP " + money(mrp)));
            else out.add(CheckResult.pass(Check.MRP, "≤ MRP " + money(mrp)));
        } else out.add(CheckResult.pass(Check.MRP, "no MRP rule"));

        if (!in.rollbackMode()) {
            // 5. minimum margin (BR-07)
            Optional<GuardrailPolicy> mm = policies.effective(PolicyType.MIN_MARGIN, country, cat, in.sku(), in.now());
            if (mm.isPresent() && in.cost() != null) {
                BigDecimal min = mm.get().decimal("minPct", BigDecimal.ZERO);
                BigDecimal floor = in.cost().multiply(BigDecimal.ONE.add(min.divide(HUNDRED, 8, RoundingMode.HALF_UP))).setScale(2, RoundingMode.HALF_UP);
                if (amount.compareTo(floor) < 0) {
                    boolean markdown = in.reasonCode() != null && MARKDOWN_REASONS.contains(in.reasonCode());
                    String msg = money(amount) + " < " + money(floor) + " (cost " + money(in.cost()) + " + " + strip(min) + "%)";
                    out.add(new CheckResult(Check.MIN_MARGIN, markdown ? Result.WARN : Result.BLOCK, "MARGIN_BELOW_FLOOR", msg));
                } else out.add(CheckResult.pass(Check.MIN_MARGIN, "margin " + strip(marginPct) + "% ≥ floor " + strip(min) + "%"));
            } else out.add(CheckResult.pass(Check.MIN_MARGIN, in.cost() == null ? "no cost on file" : "no margin policy"));

            // 6. maximum change (BR-08)
            if (changePct != null) {
                Optional<GuardrailPolicy> mc = policies.effective(PolicyType.MAX_CHANGE, country, cat, in.sku(), in.now());
                BigDecimal warn = mc.map(p -> p.decimal("warnPct", BigDecimal.valueOf(20))).orElse(BigDecimal.valueOf(20));
                BigDecimal blk = mc.map(p -> p.decimal("blockPct", BigDecimal.valueOf(50))).orElse(BigDecimal.valueOf(50));
                BigDecimal abs = changePct.abs();
                if (abs.compareTo(blk) > 0) out.add(block(Check.MAX_CHANGE, "CHANGE_EXCEEDS_BLOCK", "Δ " + signed(changePct) + "% exceeds ±" + strip(blk) + "%"));
                else if (abs.compareTo(warn) > 0) out.add(new CheckResult(Check.MAX_CHANGE, Result.WARN, "CHANGE_EXCEEDS_WARN", "Δ " + signed(changePct) + "% exceeds ±" + strip(warn) + "%"));
                else out.add(CheckResult.pass(Check.MAX_CHANGE, "Δ " + signed(changePct) + "%"));
            } else out.add(CheckResult.pass(Check.MAX_CHANGE, "new price (no current price)"));
        }

        // 7. MAP (BR-09)
        Optional<GuardrailPolicy> mapPolicy = policies.effective(PolicyType.MAP, country, cat, in.sku(), in.now());
        BigDecimal map = in.item().map(country);
        if (mapPolicy.isPresent() && map != null && amount.compareTo(map) < 0)
            out.add(new CheckResult(Check.MAP, Result.WARN, "BELOW_MAP", money(amount) + " is below supplier MAP " + money(map)));
        else out.add(CheckResult.pass(Check.MAP, map == null ? "no MAP" : "≥ MAP " + money(map)));

        // 8. competitor index (BR-10), list prices only
        Optional<GuardrailPolicy> ci = policies.effective(PolicyType.COMPETITOR_INDEX, country, cat, in.sku(), in.now());
        if (ci.isPresent() && in.competitorMedian() != null && in.priceList().type() == ListType.LIST) {
            BigDecimal low = ci.get().decimal("low", BigDecimal.valueOf(95));
            BigDecimal high = ci.get().decimal("high", BigDecimal.valueOf(105));
            BigDecimal idx = amount.multiply(HUNDRED).divide(in.competitorMedian(), 1, RoundingMode.HALF_UP);
            if (idx.compareTo(low) < 0 || idx.compareTo(high) > 0)
                out.add(new CheckResult(Check.COMPETITOR_INDEX, Result.WARN, "INDEX_OUT_OF_BAND",
                        "competitor index " + idx.toPlainString() + " is " + (idx.compareTo(low) < 0 ? "below" : "above")
                                + " the " + strip(low) + "–" + strip(high) + " band"));
            else out.add(CheckResult.pass(Check.COMPETITOR_INDEX, "index " + idx.toPlainString()));
        } else out.add(CheckResult.pass(Check.COMPETITOR_INDEX, "no competitor data"));

        // 9. price ending (FR-021) — a suggestion, never a block
        Optional<GuardrailPolicy> pe = policies.effective(PolicyType.PRICE_ENDING, country, cat, in.sku(), in.now());
        if (pe.isPresent()) {
            BigDecimal suggested = PriceEnding.apply(amount, pe.get().string("style", "WHOLE"), pe.get().decimal("minAmount", BigDecimal.ZERO));
            if (suggested.compareTo(amount) != 0) out.add(new CheckResult(Check.PRICE_ENDING, Result.PASS, "ENDING_SUGGESTED", "suggest " + money(suggested)));
            else out.add(CheckResult.pass(Check.PRICE_ENDING, "ending ok"));
        }
        return finish(out, changePct, marginPct);
    }

    private List<CheckResult> schema(LineInput in) {
        List<CheckResult> r = new ArrayList<>();
        BigDecimal a = in.amount();
        if (a == null || a.signum() <= 0 || a.compareTo(MAX_AMOUNT) > 0 || a.stripTrailingZeros().scale() > 4)
            r.add(block(Check.SCHEMA, "AMOUNT_INVALID", "Amount must be > 0, ≤ 9,999,999.9999, max 4 decimals"));
        if (in.uom() != null && !UOMS.contains(in.uom()))
            r.add(block(Check.SCHEMA, "UOM_INVALID", "UoM must be one of " + UOMS));
        if (in.effectiveFrom() == null) r.add(block(Check.SCHEMA, "PERIOD_INVALID", "effectiveFrom is required"));
        else {
            boolean nowAllowed = in.rollbackMode() || (in.effectiveNowRequested() && in.userIsApprover());
            if (!nowAllowed && in.effectiveFrom().isBefore(in.now().plus(Duration.ofMinutes(5))))
                r.add(block(Check.SCHEMA, "EFFECTIVE_IN_PAST", "effectiveFrom must be at least 5 minutes in the future"
                        + (in.effectiveNowRequested() ? " (NOW requires the approver role)" : "")));
            if (in.effectiveTo() != null && !in.effectiveTo().isAfter(in.effectiveFrom()))
                r.add(block(Check.SCHEMA, "PERIOD_INVALID", "effectiveTo must be after effectiveFrom"));
        }
        if (in.tiers() != null && !in.tiers().isEmpty()) {
            List<Tier> t = in.tiers();
            boolean ok = t.get(0).minQty().compareTo(BigDecimal.ONE) == 0;
            for (int i = 1; i < t.size() && ok; i++) ok = t.get(i).minQty().compareTo(t.get(i - 1).minQty()) > 0;
            for (Tier x : t) ok = ok && (x.amount() != null ? x.amount().signum() > 0 : x.pctOff() != null && x.pctOff().signum() >= 0 && x.pctOff().compareTo(HUNDRED) < 0);
            if (!ok) r.add(block(Check.SCHEMA, "TIERS_INVALID", "Tiers need strictly increasing minQty starting at 1 and a positive amount or % off"));
        }
        if (r.isEmpty()) r.add(CheckResult.pass(Check.SCHEMA, "valid"));
        return r;
    }

    private static LineOutcome finish(List<CheckResult> checks, BigDecimal changePct, BigDecimal marginPct) {
        Result worst = Result.PASS;
        for (CheckResult c : checks) worst = Result.worst(worst, c.result());
        return new LineOutcome(List.copyOf(checks), worst, changePct, marginPct);
    }

    private static CheckResult block(Check c, String code, String msg) {
        return new CheckResult(c, Result.BLOCK, code, msg);
    }

    private static String money(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String strip(BigDecimal v) {
        return v == null ? "—" : v.stripTrailingZeros().toPlainString();
    }

    private static String signed(BigDecimal v) {
        return (v.signum() > 0 ? "+" : "") + v.toPlainString();
    }
}
