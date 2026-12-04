package com.retail.pricing.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Exact money value (ADR-006). Arithmetic is carried at scale 4; {@link #rounded()} applies the
 * currency minor unit with HALF_UP (BR-05). Never use double for amounts.
 */
public record Money(BigDecimal amount, String currency) implements Comparable<Money> {

    public static final int CALC_SCALE = 4;

    public Money {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        amount = amount.setScale(CALC_SCALE, RoundingMode.HALF_UP);
    }

    public static Money of(String amount, String currency) {
        return new Money(new BigDecimal(amount), currency);
    }

    public static Money of(BigDecimal amount, String currency) {
        return new Money(amount, currency);
    }

    /** Round to the currency's ISO 4217 minor unit, HALF_UP. */
    public Money rounded() {
        return new Money(amount.setScale(CurrencyUnits.minorUnits(currency), RoundingMode.HALF_UP), currency);
    }

    public Money times(BigDecimal factor) {
        return new Money(amount.multiply(factor), currency);
    }

    /** Amount formatted at the currency minor unit, e.g. "459.08" or "1290" for JPY. */
    public String display() {
        return amount.setScale(CurrencyUnits.minorUnits(currency), RoundingMode.HALF_UP).toPlainString();
    }

    @Override
    public int compareTo(Money o) {
        if (!currency.equals(o.currency)) throw new IllegalArgumentException("Currency mismatch " + currency + "/" + o.currency);
        return amount.compareTo(o.amount);
    }

    @Override
    public String toString() {
        return display() + " " + currency;
    }
}
