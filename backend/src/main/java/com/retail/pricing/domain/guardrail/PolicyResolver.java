package com.retail.pricing.domain.guardrail;

import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.model.Model;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Picks the effective policy: SKU → CATEGORY (deepest) → COUNTRY → GLOBAL, then latest effectiveFrom (FR-032). */
public final class PolicyResolver {

    private final List<GuardrailPolicy> policies;

    public PolicyResolver(List<GuardrailPolicy> policies) {
        this.policies = List.copyOf(policies);
    }

    public Optional<GuardrailPolicy> effective(PolicyType type, String country, String categoryPath, String sku, Instant asOf) {
        return policies.stream()
                .filter(p -> p.type() == type)
                .filter(p -> p.effectiveFrom() == null || !p.effectiveFrom().isAfter(asOf))
                .filter(p -> switch (p.scopeType()) {
                    case GLOBAL -> true;
                    case COUNTRY -> p.scopeValue() != null && p.scopeValue().equals(country);
                    case CATEGORY -> Model.categoryMatches(categoryPath, p.scopeValue());
                    case SKU -> p.scopeValue() != null && p.scopeValue().equals(sku);
                })
                .max(Comparator.<GuardrailPolicy>comparingInt(p -> p.scopeType().rank)
                        .thenComparingInt(p -> p.scopeType() == GuardrailTypes.ScopeType.CATEGORY ? Model.categoryDepth(p.scopeValue()) : 0)
                        .thenComparing(p -> p.effectiveFrom() == null ? Instant.EPOCH : p.effectiveFrom()));
    }

    public List<GuardrailPolicy> all() {
        return policies;
    }
}
