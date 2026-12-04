package com.retail.pricing.domain.guardrail;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Price-ending rules (FR-021, BR-05). Applied at authoring time only, never during resolution.
 * Styles: WHOLE (₹459.08 → ₹459.00), END_9 (next whole amount ending in 9: ₹452 → ₹459), DOT_99 (nearest x.99).
 */
public final class PriceEnding {
    private PriceEnding() {}

    public static BigDecimal apply(BigDecimal amount, String style, BigDecimal minAmount) {
        if (amount == null) return null;
        if (minAmount != null && amount.compareTo(minAmount) < 0) return amount.setScale(2, RoundingMode.HALF_UP);
        return switch (style == null ? "WHOLE" : style) {
            case "END_9" -> {
                BigDecimal whole = amount.setScale(0, RoundingMode.CEILING);
                int lastDigit = whole.remainder(BigDecimal.TEN).intValue();
                yield whole.add(BigDecimal.valueOf((9 - lastDigit + 10) % 10)).setScale(2, RoundingMode.UNNECESSARY);
            }
            case "DOT_99" -> {
                BigDecimal r = amount.setScale(0, RoundingMode.HALF_UP).subtract(new BigDecimal("0.01"));
                yield r.signum() > 0 ? r : new BigDecimal("0.99");
            }
            default -> amount.setScale(0, RoundingMode.HALF_UP).setScale(2, RoundingMode.UNNECESSARY);
        };
    }
}
