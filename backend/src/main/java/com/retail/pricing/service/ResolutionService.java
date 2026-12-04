package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.DomainException;
import com.retail.pricing.domain.Enums.Channel;
import com.retail.pricing.domain.resolution.PriceResolver;
import com.retail.pricing.domain.resolution.ResolutionTypes.Candidate;
import com.retail.pricing.domain.resolution.ResolutionTypes.PriceLineRequest;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolveContext;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolvedLine;
import com.retail.pricing.domain.Money;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.ApiException.FieldError;
import com.retail.pricing.web.dto.Dtos.ExplainDto;
import com.retail.pricing.web.dto.Dtos.MoneyDto;
import com.retail.pricing.web.dto.Dtos.ResolveLineDto;
import com.retail.pricing.web.dto.Dtos.ResolveRequest;
import com.retail.pricing.web.dto.Dtos.ResolveResponse;
import com.retail.pricing.web.dto.Dtos.ResolvedLineDto;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** UC-09 / FR-050…FR-056: validates the request (FRD §5.1), maps store → zone and runs the resolver. */
@Service
public class ResolutionService {

    private static final Pattern SKU = Pattern.compile("^[0-9A-Z-]{1,20}$");
    private static final Pattern QTY = Pattern.compile("^\\d{1,9}(\\.\\d{1,3})?$");
    private static final java.util.Set<String> UOMS = java.util.Set.of("EA", "CS", "KG", "L", "PK");
    private static final BigDecimal MAX_QTY = BigDecimal.valueOf(100_000);

    private final PriceResolver resolver;
    private final ReferenceRepository ref;
    private final Clock clock;
    private final Timer timer;

    public ResolutionService(PriceResolver resolver, ReferenceRepository ref, Clock clock, MeterRegistry registry, PricingProperties props) {
        this.resolver = resolver;
        this.ref = ref;
        this.clock = clock;
        this.timer = Timer.builder("pricing.resolve.latency").publishPercentiles(0.5, 0.95, 0.99).register(registry);
    }

    public ResolveResponse resolve(ResolveRequest req) {
        return timer.record(() -> doResolve(req));
    }

    private ResolveResponse doResolve(ResolveRequest req) {
        List<FieldError> errors = new ArrayList<>();
        if (req.lines().size() > 500)
            throw new ApiException(400, "BATCH_TOO_LARGE", "Batch too large", "At most 500 lines per call (E-03)");
        boolean explain = Boolean.TRUE.equals(req.explain());
        if (explain && req.lines().size() > 50) errors.add(new FieldError("explain", "EXPLAIN_LIMIT", "explain=true allows at most 50 lines"));

        Channel channel = null;
        try {
            channel = Channel.valueOf(req.channel());
        } catch (Exception e) {
            errors.add(new FieldError("channel", "ENUM", "One of STORE, ECOM, APP, B2B, MARKETPLACE"));
        }

        Instant now = clock.instant();
        Instant asOf = now;
        if (req.asOf() != null && !req.asOf().isBlank()) {
            try {
                asOf = OffsetDateTime.parse(req.asOf()).toInstant();
                if (asOf.isAfter(now.plus(400, ChronoUnit.DAYS)) || asOf.isBefore(now.minus(7 * 366, ChronoUnit.DAYS)))
                    errors.add(new FieldError("asOf", "RANGE", "asOf must be within now − 7 years … now + 400 days"));
            } catch (Exception e) {
                errors.add(new FieldError("asOf", "FORMAT", "RFC 3339 timestamp expected"));
            }
        }

        for (int i = 0; i < req.lines().size(); i++) {
            ResolveLineDto l = req.lines().get(i);
            if (l.sku() == null || !SKU.matcher(l.sku()).matches()) errors.add(new FieldError("lines[" + i + "].sku", "PATTERN", "^[0-9A-Z-]{1,20}$"));
            if (l.uom() != null && !l.uom().isBlank() && !UOMS.contains(l.uom())) errors.add(new FieldError("lines[" + i + "].uom", "ENUM", "EA, CS, KG, L or PK"));
            if (l.qty() == null || !QTY.matcher(l.qty()).matches() || new BigDecimal(l.qty()).signum() <= 0 || new BigDecimal(l.qty()).compareTo(MAX_QTY) > 0)
                errors.add(new FieldError("lines[" + i + "].qty", "RANGE", "qty must be > 0 and ≤ 100,000 with ≤ 3 decimals"));
        }

        String zone = req.zone();
        String storeTrace = null;
        if (req.storeId() != null && !req.storeId().isBlank()) {
            var sz = ref.storeZone(req.storeId(), asOf);
            if (sz.isEmpty()) errors.add(new FieldError("storeId", "UNKNOWN_STORE", "Store " + req.storeId() + " has no zone at " + asOf));
            else {
                zone = sz.get().zone();
                storeTrace = "zone " + req.storeId() + " → " + zone + " (since " + sz.get().validFrom().toString().substring(0, 10) + ")";
            }
        } else if (zone == null || zone.isBlank()) {
            errors.add(new FieldError("storeId", "REQUIRED", "storeId or zone is required"));
        }
        if (!errors.isEmpty()) throw ApiException.badRequest("Request has " + errors.size() + " invalid field(s)", errors);

        List<PriceLineRequest> lines = new ArrayList<>();
        for (int i = 0; i < req.lines().size(); i++) {
            ResolveLineDto l = req.lines().get(i);
            lines.add(new PriceLineRequest(l.lineId() == null ? String.valueOf(i + 1) : l.lineId(), l.sku(),
                    l.uom() == null || l.uom().isBlank() ? null : l.uom(), new BigDecimal(l.qty())));
        }
        List<ResolvedLine> resolved;
        try {
            resolved = resolver.resolve(new ResolveContext(zone, channel, blankToNull(req.accountId()), asOf, explain), lines);
        } catch (DomainException e) {
            throw ApiException.badRequest(e.code(), e.getMessage());
        }
        String traceId = UUID.randomUUID().toString().replace("-", "");
        final String st = storeTrace;
        List<ResolvedLineDto> out = resolved.stream().map(r -> toDto(r, st)).toList();
        return new ResolveResponse(traceId, zone, blankToNull(req.storeId()), asOf, channel.name(), blankToNull(req.accountId()), out);
    }

    private static ResolvedLineDto toDto(ResolvedLine r, String storeTrace) {
        List<ExplainDto> explain = r.explain() == null ? null : r.explain().stream()
                .map((Candidate c) -> new ExplainDto(c.source().name(),
                        c.amount() == null ? null : MoneyDto.of(Money.of(c.amount(), r.unitPrice() != null ? r.unitPrice().currency() : "INR").rounded()),
                        c.outcome().name(), c.reason())).toList();
        List<String> trace = r.trace();
        if (trace != null && storeTrace != null) {
            trace = new ArrayList<>(trace);
            trace.add(0, storeTrace);
        }
        return new ResolvedLineDto(r.lineId(), r.status().name(), r.sku(), r.uom(), r.qty() == null ? null : r.qty().stripTrailingZeros().toPlainString(),
                MoneyDto.of(r.unitPrice()), MoneyDto.of(r.extendedPrice()), MoneyDto.of(r.basePrice()), r.taxInclusive(),
                r.priceSource() == null ? null : r.priceSource().name(), r.priceRecordId() == null ? null : r.priceRecordId().toString(),
                r.priceRecordVersion(), r.contractId(), r.promoEventId(), MoneyDto.of(r.lowestPrior30d()),
                r.warnings() == null || r.warnings().isEmpty() ? null : r.warnings(), explain, trace);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
