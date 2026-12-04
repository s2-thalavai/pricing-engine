package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.guardrail.GuardrailEngine;
import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineInput;
import com.retail.pricing.domain.guardrail.GuardrailTypes.LineOutcome;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.Result;
import com.retail.pricing.domain.guardrail.PolicyResolver;
import com.retail.pricing.domain.guardrail.PriceEnding;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.ZoneInfo;
import com.retail.pricing.domain.resolution.PriceBook;
import com.retail.pricing.domain.simulation.SimulationCalculator;
import com.retail.pricing.domain.simulation.SimulationCalculator.CellInput;
import com.retail.pricing.domain.simulation.SimulationCalculator.CellResult;
import com.retail.pricing.domain.simulation.SimulationCalculator.Summary;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.repo.JobRepository.SimulationRow;
import com.retail.pricing.repo.PolicyRepository;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.dto.Dtos.ScenarioDto;
import com.retail.pricing.web.dto.Dtos.SimulationDto;
import com.retail.pricing.web.dto.Dtos.SimulationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** price-simulation-service (FR-040…FR-044): asynchronous what-if runs with SSE progress. */
@Service
public class SimulationService {

    private static final Logger log = LoggerFactory.getLogger(SimulationService.class);

    private final JobRepository jobs;
    private final ReferenceRepository ref;
    private final ChangeRequestRepository crs;
    private final PolicyRepository policies;
    private final PriceBook book;
    private final GuardrailEngine engine;
    private final SimulationEventHub hub;
    private final ThreadPoolTaskExecutor executor;
    private final Clock clock;
    private final PricingProperties props;

    public SimulationService(JobRepository jobs, ReferenceRepository ref, ChangeRequestRepository crs, PolicyRepository policies, PriceBook book,
                             GuardrailEngine engine, SimulationEventHub hub, @Qualifier("jobExecutor") ThreadPoolTaskExecutor executor,
                             Clock clock, PricingProperties props) {
        this.jobs = jobs;
        this.ref = ref;
        this.crs = crs;
        this.policies = policies;
        this.book = book;
        this.engine = engine;
        this.hub = hub;
        this.executor = executor;
        this.clock = clock;
        this.props = props;
    }

    public SimulationDto start(SimulationRequest req) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.ANALYST, CurrentUser.APPROVER)) throw ApiException.forbidden("Requires pricing.analyst or pricing.approver");
        boolean fromCr = req.changeRequestId() != null && !req.changeRequestId().isBlank();
        if (!fromCr && req.scenario() == null) throw ApiException.badRequest("VALIDATION_FAILED", "Give a changeRequestId or a scenario");
        if (fromCr && crs.find(req.changeRequestId()).isEmpty()) throw ApiException.notFound("Change request " + req.changeRequestId());
        if (!fromCr && req.scenario().adjustmentPct() == null) throw ApiException.badRequest("VALIDATION_FAILED", "scenario.adjustmentPct is required");
        String id = jobs.nextSimulationId();
        String name = fromCr ? "CR " + req.changeRequestId()
                : Optional.ofNullable(req.scenario().name()).filter(s -> !s.isBlank()).orElse(defaultName(req.scenario()));
        Map<String, Object> scenario = new LinkedHashMap<>();
        if (fromCr) scenario.put("changeRequestId", req.changeRequestId());
        if (req.scenario() != null) scenario.put("scenario", req.scenario());
        scenario.put("elasticityVersion", req.elasticityVersion() == null ? ref.latestElasticityVersion() : req.elasticityVersion());
        jobs.insertSimulation(id, name, fromCr ? req.changeRequestId() : null, scenario, u.username());
        if (fromCr) jobs.linkSimulationToCr(req.changeRequestId(), id);
        executor.execute(() -> UserContext.runAs(u, () -> run(id, req, (String) scenario.get("elasticityVersion"))));
        return get(id, false);
    }

    public SimulationDto get(String id, boolean withCells) {
        return jobs.simulation(id, withCells).map(SimulationService::toDto).orElseThrow(() -> ApiException.notFound("Simulation " + id));
    }

    public List<SimulationDto> list(int limit) {
        return jobs.simulations(limit).stream().map(SimulationService::toDto).toList();
    }

    public SseEmitter events(String id, Long lastEventId) {
        SimulationRow s = jobs.simulation(id, false).orElseThrow(() -> ApiException.notFound("Simulation " + id));
        if (!hub.knows(id) && ("COMPLETED".equals(s.status()) || "FAILED".equals(s.status())))
            return hub.replayTerminal(s.status().toLowerCase(), Map.of("status", s.status(), "summary", s.summary() == null ? Map.of() : s.summary()));
        return hub.subscribe(id, lastEventId);
    }

    private void run(String id, SimulationRequest req, String elasticityVersion) {
        Instant started = clock.instant();
        try {
            jobs.simulationProgress(id, "RUNNING", BigDecimal.ZERO);
            hub.publish(id, "progress", Map.of("pct", 0, "cellsDone", 0, "status", "RUNNING"));
            List<CellInput> inputs = req.changeRequestId() != null && !req.changeRequestId().isBlank()
                    ? cellsFromCr(req.changeRequestId()) : cellsFromScenario(req.scenario());
            PolicyResolver pr = new PolicyResolver(policies.all());
            List<CellResult> results = new ArrayList<>();
            int total = inputs.size();
            for (int i = 0; i < total; i++) {
                CellInput in = inputs.get(i);
                CellInput withElasticity = new CellInput(in.sku(), in.name(), in.zone(), in.categoryPath(), in.currentPrice(), in.newPrice(), in.cost(),
                        in.units13w(), ref.elasticity(in.categoryPath(), elasticityVersion).map(BigDecimal::doubleValue).orElse(-1.0), in.competitorMedian());
                inputs.set(i, withElasticity);
                results.add(SimulationCalculator.cell(withElasticity, violations(withElasticity, pr)));
                if (props.simulation().cellDelayMs() > 0) Thread.sleep(props.simulation().cellDelayMs());
                BigDecimal pct = BigDecimal.valueOf((i + 1) * 100.0 / total).setScale(1, RoundingMode.HALF_UP);
                jobs.simulationProgress(id, "RUNNING", pct);
                hub.publish(id, "progress", Map.of("pct", pct, "cellsDone", i + 1, "cells", total, "status", "RUNNING"));
            }
            Summary summary = SimulationCalculator.summarize(results, inputs);
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("asOf", started.toString());
            snapshot.put("priceSnapshot", started.toString());
            snapshot.put("costAsOf", started.toString());
            snapshot.put("salesSnapshot", inputs.isEmpty() ? null : ref.sales(inputs.get(0).sku(), inputs.get(0).zone()).map(ReferenceRepository.SalesRow::snapshotVersion).orElse(null));
            snapshot.put("elasticityVersion", elasticityVersion);
            snapshot.put("durationMs", Duration.between(started, clock.instant()).toMillis());
            jobs.completeSimulation(id, summary, results, snapshot);
            hub.publish(id, "completed", Map.of("status", "COMPLETED", "summary", summary));
        } catch (Exception e) {
            log.error("Simulation {} failed", id, e);
            jobs.failSimulation(id, e.getMessage());
            hub.publish(id, "failed", Map.of("status", "FAILED", "error", String.valueOf(e.getMessage())));
        }
    }

    /** Explicit lines of a change request, one cell per line × zone. */
    private List<CellInput> cellsFromCr(String crId) {
        List<CellInput> out = new ArrayList<>();
        for (var l : crs.lines(crId)) {
            if (l.amount() == null || l.sku() == null) continue;
            Optional<PriceListInfo> pl = ref.priceList(l.priceListCode());
            Optional<ItemInfo> item = book.item(l.sku());
            if (pl.isEmpty() || item.isEmpty()) continue;
            List<String> zones = pl.get().zone() != null ? List.of(pl.get().zone())
                    : ref.zones().stream().filter(z -> z.country().equals(pl.get().country())).map(ZoneInfo::code).toList();
            for (String z : zones) {
                BigDecimal current = l.currentAmount() != null ? l.currentAmount() : currentPrice(item.get(), z).orElse(null);
                Optional<BigDecimal> units = ref.sales(l.sku(), z).map(ReferenceRepository.SalesRow::units);
                if (current == null || units.isEmpty()) continue;
                out.add(new CellInput(l.sku(), item.get().name(), z, item.get().categoryPath(), current, l.amount(),
                        ref.cost(l.sku(), clock.instant()).orElse(null), units.get(), -1.0, ref.competitorMedian(l.sku(), z).orElse(null)));
            }
        }
        return out;
    }

    /** Rule-based scenario: "+x% on categories in zones" (FR-040). */
    private List<CellInput> cellsFromScenario(ScenarioDto s) {
        List<String> zoneCodes = s.zones() == null || s.zones().isEmpty() ? ref.zones().stream().map(ZoneInfo::code).toList() : s.zones();
        PolicyResolver pr = new PolicyResolver(policies.all());
        BigDecimal factor = BigDecimal.ONE.add(s.adjustmentPct().divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP));
        List<CellInput> out = new ArrayList<>();
        for (ItemInfo it : ref.itemsInCategories(s.categoryPaths())) {
            for (String z : zoneCodes) {
                Optional<ZoneInfo> zone = ref.zone(z);
                Optional<BigDecimal> current = currentPrice(it, z);
                Optional<BigDecimal> units = ref.sales(it.sku(), z).map(ReferenceRepository.SalesRow::units);
                if (zone.isEmpty() || current.isEmpty() || units.isEmpty()) continue;
                BigDecimal np = current.get().multiply(factor).setScale(2, RoundingMode.HALF_UP);
                if (Boolean.TRUE.equals(s.applyEnding())) {
                    Optional<GuardrailPolicy> pe = pr.effective(PolicyType.PRICE_ENDING, zone.get().country(), it.categoryPath(), it.sku(), clock.instant());
                    if (pe.isPresent()) np = PriceEnding.apply(np, pe.get().string("style", "WHOLE"), pe.get().decimal("minAmount", BigDecimal.ZERO));
                }
                out.add(new CellInput(it.sku(), it.name(), z, it.categoryPath(), current.get(), np, ref.cost(it.sku(), clock.instant()).orElse(null),
                        units.get(), -1.0, ref.competitorMedian(it.sku(), z).orElse(null)));
            }
        }
        return out;
    }

    /** Current shelf price: zone-specific STORE/ALL list price, national fallback. */
    private Optional<BigDecimal> currentPrice(ItemInfo it, String zoneCode) {
        Optional<ZoneInfo> zone = ref.zone(zoneCode);
        if (zone.isEmpty()) return Optional.empty();
        Instant now = clock.instant();
        return book.prices(it.sku(), it.baseUom()).stream()
                .filter(p -> p.listType() == ListType.LIST && p.activeAt(now) && zone.get().currency().equals(p.currency()))
                .filter(p -> ("STORE".equals(p.channel()) || "ALL".equals(p.channel())))
                .filter(p -> zoneCode.equals(p.zone()) || (p.zone() == null && zone.get().country().equals(p.country())))
                .max(Comparator.comparingInt((PriceRecord p) -> p.zone() != null ? 1 : 0).thenComparing(p -> -p.priority()))
                .map(PriceRecord::amount);
    }

    private List<String> violations(CellInput c, PolicyResolver pr) {
        Optional<ZoneInfo> zone = ref.zone(c.zone());
        Optional<ItemInfo> item = book.item(c.sku());
        if (zone.isEmpty() || item.isEmpty()) return List.of();
        PriceListInfo pl = new PriceListInfo(0, "SIM", "Simulation", ListType.LIST, zone.get().currency(), "STORE", c.zone(), zone.get().country(), 100, "ACTIVE");
        Instant now = clock.instant();
        LineOutcome o = engine.validate(new LineInput(0, "SIM", c.sku(), item.get().baseUom(), c.newPrice(), now.plus(Duration.ofDays(1)), null, false,
                null, "COMPETITIVE", pl, item.get(), true, c.cost(), c.currentPrice(), c.competitorMedian(), false, false, false, false, now), pr);
        return o.checks().stream().filter(k -> k.result() != Result.PASS).map(k -> shortCode(k.code())).distinct().toList();
    }

    private static String shortCode(String code) {
        return switch (code) {
            case "INDEX_OUT_OF_BAND" -> "INDEX";
            case "MRP_EXCEEDED" -> "MRP";
            case "MARGIN_BELOW_FLOOR" -> "MARGIN";
            case "CHANGE_EXCEEDS_WARN", "CHANGE_EXCEEDS_BLOCK" -> "MAX_CHANGE";
            case "BELOW_MAP" -> "MAP";
            default -> code;
        };
    }

    private static String defaultName(ScenarioDto s) {
        String cats = s.categoryPaths() == null || s.categoryPaths().isEmpty() ? "All categories" : String.join(", ", s.categoryPaths());
        return cats + " " + (s.adjustmentPct().signum() >= 0 ? "+" : "") + s.adjustmentPct().stripTrailingZeros().toPlainString() + "%";
    }

    private static SimulationDto toDto(SimulationRow s) {
        return new SimulationDto(s.id(), s.name(), s.status(), s.progressPct(), s.summary(), s.cells(), s.inputs(), s.scenario(), s.crId(),
                s.createdBy(), s.createdAt(), s.completedAt(), s.error());
    }
}
