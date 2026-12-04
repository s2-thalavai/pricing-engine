package com.retail.pricing.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** ISO 4217 minor-unit registry (FR-003). Seeded with defaults, overwritten from the currency table at startup. */
public final class CurrencyUnits {

    private static final Map<String, Integer> MINOR = new ConcurrentHashMap<>(Map.of(
            "INR", 2, "USD", 2, "EUR", 2, "GBP", 2, "JPY", 0, "KWD", 3));

    private CurrencyUnits() {}

    public static int minorUnits(String currency) {
        return MINOR.getOrDefault(currency, 2);
    }

    public static void register(String currency, int minorUnits) {
        MINOR.put(currency, minorUnits);
    }

    public static BigDecimal round(BigDecimal amount, String currency) {
        return amount.setScale(minorUnits(currency), RoundingMode.HALF_UP);
    }
}
