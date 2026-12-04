package com.retail.pricing.domain.guardrail;

import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.model.Model.Tier;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class GuardrailTypes {
    private GuardrailTypes() {}

    /** FR-030 pipeline order. */
    public enum Check { SCHEMA, REFERENCE, OVERLAP, MRP, MIN_MARGIN, MAX_CHANGE, MAP, COMPETITOR_INDEX, PRICE_ENDING }

    public enum Result {
        PASS(0), WARN(1), BLOCK(2);
        public final int severity;
        Result(int s) { this.severity = s; }
        public static Result worst(Result a, Result b) { return a.severity >= b.severity ? a : b; }
    }

    public enum PolicyType { MIN_MARGIN, MAX_CHANGE, MRP_CEILING, MAP, COMPETITOR_INDEX, PRICE_ENDING }

    public enum ScopeType {
        GLOBAL(1), COUNTRY(2), CATEGORY(3), SKU(4);
        public final int rank;
        ScopeType(int r) { this.rank = r; }
    }

    public record CheckResult(Check check, Result result, String code, String message) {
        public static CheckResult pass(Check c, String msg) { return new CheckResult(c, Result.PASS, null, msg); }
    }

    /** FR-032: parameters per scope; the most specific scope wins. */
    public record GuardrailPolicy(Long id, PolicyType type, ScopeType scopeType, String scopeValue,
                                  Map<String, Object> params, String mode, Instant effectiveFrom, String createdBy) {
        public BigDecimal decimal(String key, BigDecimal dflt) {
            Object v = params == null ? null : params.get(key);
            if (v == null) return dflt;
            return v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
        }
        public String string(String key, String dflt) {
            Object v = params == null ? null : params.get(key);
            return v == null ? dflt : v.toString();
        }
    }

    /**
     * Everything the pipeline needs to judge one authoring line. Lookups (price list, item, cost, current price,
     * overlap) are performed by the caller so the engine stays pure.
     */
    public record LineInput(
            int lineNo, String priceListCode, String sku, String uom, BigDecimal amount,
            Instant effectiveFrom, Instant effectiveTo, boolean effectiveNowRequested,
            List<Tier> tiers, String reasonCode,
            PriceListInfo priceList, ItemInfo item, boolean inUserScope,
            BigDecimal cost, BigDecimal currentAmount, BigDecimal competitorMedian,
            boolean overlapsExisting, boolean overlapsInRequest,
            boolean rollbackMode, boolean userIsApprover, Instant now) {}

    public record LineOutcome(List<CheckResult> checks, Result worst, BigDecimal changePct, BigDecimal marginPct) {
        public boolean has(Result r) { return worst == r; }
    }
}
