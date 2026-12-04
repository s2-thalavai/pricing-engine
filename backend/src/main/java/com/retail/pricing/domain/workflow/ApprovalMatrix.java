package com.retail.pricing.domain.workflow;

import java.math.BigDecimal;
import java.util.List;

/**
 * BR-12 approval matrix, evaluated on submit (FR-033).
 * <ul>
 *   <li>No approval: |Δ| ≤ autoMaxPct AND lines ≤ autoMaxLines AND no WARN.</li>
 *   <li>Pricing Manager: |Δ| ≤ pmMaxPct OR lines ≤ pmMaxLines (as written in BR-12).</li>
 *   <li>Pricing Manager + Finance Controller: otherwise, and for any contract below its floor.</li>
 * </ul>
 * |Δ| is the largest absolute line change in the request.
 */
public record ApprovalMatrix(BigDecimal autoMaxPct, int autoMaxLines, BigDecimal pmMaxPct, int pmMaxLines) {

    public static final String PRICING_MANAGER = "PRICING_MANAGER";
    public static final String FINANCE_CONTROLLER = "FINANCE_CONTROLLER";

    public static ApprovalMatrix defaults() {
        return new ApprovalMatrix(BigDecimal.valueOf(5), 500, BigDecimal.valueOf(20), 10_000);
    }

    public List<String> requiredGroups(int lineCount, BigDecimal maxAbsChangePct, int warnCount, boolean contractBelowFloor) {
        BigDecimal d = maxAbsChangePct == null ? BigDecimal.ZERO : maxAbsChangePct.abs();
        if (contractBelowFloor) return List.of(PRICING_MANAGER, FINANCE_CONTROLLER);
        if (d.compareTo(autoMaxPct) <= 0 && lineCount <= autoMaxLines && warnCount == 0) return List.of();
        if (d.compareTo(pmMaxPct) <= 0 || lineCount <= pmMaxLines) return List.of(PRICING_MANAGER);
        return List.of(PRICING_MANAGER, FINANCE_CONTROLLER);
    }
}
