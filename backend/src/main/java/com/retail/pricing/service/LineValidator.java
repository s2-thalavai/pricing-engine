package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.guardrail.GuardrailEngine;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineInput;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineOutcome;
import com.retail.pricing.domain.guardrail.PolicyResolver;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.model.Model.Tier;
import com.retail.pricing.repo.ChangeRequestRepository.LineRow;
import com.retail.pricing.repo.PolicyRepository;
import com.retail.pricing.repo.PriceRepository;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.web.dto.Dtos.CrLineInput;
import com.retail.pricing.web.dto.Dtos.TierDto;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns authoring input into a validated CR line: parses (FRD §5.2), looks up reference data, current price,
 * cost, competitor price and overlaps, then runs the FR-030 pipeline.
 */
@Component
public class LineValidator {

    /** Parsed line before validation. */
    public record Draft(int lineNo, String priceListCode, String sku, String uom, BigDecimal amount, Instant effectiveFrom,
                        Instant effectiveTo, boolean effectiveNow, String tierMode, List<Tier> tiers, String promoEventId,
                        boolean parseError, UUID previousPriceId, boolean restoreNone) {}

    private final ReferenceRepository ref;
    private final PriceRepository prices;
    private final PolicyRepository policies;
    private final GuardrailEngine engine;
    private final Clock clock;
    private final ZoneId zone;

    public LineValidator(ReferenceRepository ref, PriceRepository prices, PolicyRepository policies, GuardrailEngine engine,
                         Clock clock, PricingProperties props) {
        this.ref = ref;
        this.prices = prices;
        this.policies = policies;
        this.engine = engine;
        this.clock = clock;
        this.zone = props.zone();
    }

    public PolicyResolver policyResolver() {
        return new PolicyResolver(policies.all());
    }

    public Draft parse(int lineNo, CrLineInput in) {
        boolean err = false;
        BigDecimal amount = null;
        try {
            amount = in.amount() == null ? null : new BigDecimal(in.amount().trim());
        } catch (NumberFormatException e) {
            err = true;
        }
        boolean now = in.effectiveFrom() != null && "NOW".equalsIgnoreCase(in.effectiveFrom().trim());
        Instant from = now ? clock.instant() : parseTime(in.effectiveFrom());
        Instant to = parseTime(in.effectiveTo());
        List<Tier> tiers = new ArrayList<>();
        if (in.tiers() != null) {
            for (TierDto t : in.tiers()) {
                if (t == null || t.minQty() == null || t.minQty().isBlank()) continue;
                try {
                    tiers.add(new Tier(new BigDecimal(t.minQty()), blank(t.amount()) ? null : new BigDecimal(t.amount()),
                            blank(t.pctOff()) ? null : new BigDecimal(t.pctOff())));
                } catch (NumberFormatException e) {
                    err = true;
                }
            }
        }
        String uom = blank(in.uom()) ? null : in.uom().trim().toUpperCase();
        return new Draft(lineNo, trim(in.priceListCode()), trim(in.sku()), uom, amount, from, to, now,
                tiers.isEmpty() ? null : (blank(in.tierMode()) ? "VOLUME" : in.tierMode().trim().toUpperCase()), tiers.isEmpty() ? null : tiers,
                blank(in.promoEventId()) ? null : in.promoEventId().trim(), err, null, false);
    }

    /** ISO-8601 with offset, or a local date-time / date interpreted in the business time zone. */
    public Instant parseTime(String s) {
        if (blank(s)) return null;
        String v = s.trim();
        try {
            return OffsetDateTime.parse(v).toInstant();
        } catch (Exception ignored) { }
        try {
            return LocalDateTime.parse(v).atZone(zone).toInstant();
        } catch (Exception ignored) { }
        try {
            return java.time.LocalDate.parse(v).atStartOfDay(zone).toInstant();
        } catch (Exception ignored) { }
        return null;
    }

    /**
     * Validates a draft. {@code siblings} are the other lines of the same CR (for in-request overlap).
     */
    public LineRow validate(String crId, Draft d, String reasonCode, CurrentUser user, List<Draft> siblings,
                            PolicyResolver pr, boolean rollbackMode) {
        Instant now = clock.instant();
        Optional<PriceListInfo> pl = d.priceListCode() == null ? Optional.empty() : ref.priceList(d.priceListCode());
        Optional<ItemInfo> item = d.sku() == null ? Optional.empty() : ref.item(d.sku());
        String uom = d.uom() != null ? d.uom() : item.map(ItemInfo::baseUom).orElse("EA");

        BigDecimal current = null;
        UUID truncateId = d.previousPriceId();
        boolean overlapExisting = false;
        BigDecimal cost = null;
        BigDecimal comp = null;
        boolean scope = true;
        if (pl.isPresent() && item.isPresent()) {
            long plId = pl.get().id();
            current = prices.liveAt(plId, d.sku(), uom, now).map(PriceRepository.PriceRow::amount).orElse(null);
            if (d.effectiveFrom() != null && !rollbackMode) {
                overlapExisting = prices.overlapsExisting(plId, d.sku(), uom, d.effectiveFrom(), d.effectiveTo());
                truncateId = prices.openEndedBefore(plId, d.sku(), uom, d.effectiveFrom()).map(PriceRepository.PriceRow::id).orElse(null);
            }
            cost = ref.cost(d.sku(), d.effectiveFrom() != null ? d.effectiveFrom() : now).orElse(null);
            comp = ref.competitorMedianForList(d.sku(), pl.get()).orElse(null);
            scope = user == null || (user.inCountry(pl.get().country()) && user.inCategory(item.get().categoryPath()));
        }
        boolean overlapInRequest = false;
        if (d.effectiveFrom() != null) {
            for (Draft s : siblings) {
                if (s.lineNo() == d.lineNo() || s.effectiveFrom() == null) continue;
                if (Objects.equals(s.priceListCode(), d.priceListCode()) && Objects.equals(s.sku(), d.sku())
                        && Objects.equals(s.uom() == null ? uom : s.uom(), uom)
                        && overlaps(s.effectiveFrom(), s.effectiveTo(), d.effectiveFrom(), d.effectiveTo())) {
                    overlapInRequest = true;
                }
            }
        }
        LineInput in = new LineInput(d.lineNo(), d.priceListCode(), d.sku(), uom, d.parseError() ? null : d.amount(), d.effectiveFrom(),
                d.effectiveTo(), d.effectiveNow(), d.tiers(), reasonCode, pl.orElse(null), item.orElse(null), scope, cost, current, comp,
                overlapExisting, overlapInRequest, rollbackMode, user != null && user.hasRole(CurrentUser.APPROVER), now);
        LineOutcome o = d.restoreNone() ? null : engine.validate(in, pr);
        return new LineRow(crId, d.lineNo(), d.priceListCode(), d.sku(), uom, d.amount(), d.effectiveFrom(), d.effectiveTo(), d.effectiveNow(),
                d.tierMode(), d.tiers(), d.promoEventId(), current, o == null ? null : o.changePct(), o == null ? null : o.marginPct(),
                o == null ? List.of() : o.checks(), o == null ? "PASS" : o.worst().name(), truncateId, null, d.restoreNone());
    }

    private static boolean overlaps(Instant aFrom, Instant aTo, Instant bFrom, Instant bTo) {
        boolean aBeforeB = aTo != null && !aTo.isAfter(bFrom);
        boolean bBeforeA = bTo != null && !bTo.isAfter(aFrom);
        return !(aBeforeB || bBeforeA);
    }

    public static Draft fromRow(LineRow r) {
        return new Draft(r.lineNo(), r.priceListCode(), r.sku(), r.uom(), r.amount(), r.effectiveFrom(), r.effectiveTo(), r.effectiveNow(),
                r.tierMode(), r.tiers(), r.promoEventId(), false, r.previousPriceId(), r.restoreNone());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }
}
