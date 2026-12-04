package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.repo.AuditRepository;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.ContractRepository;
import com.retail.pricing.repo.Db;
import com.retail.pricing.repo.OutboxRepository;
import com.retail.pricing.repo.PolicyRepository;
import com.retail.pricing.repo.PriceRepository;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Dashboard, delta feed (FR-057), Omnibus (FR-072) and report exports (FR-073). */
@Service
public class ReportService {

    private final AuditRepository audit;
    private final ChangeRequestRepository crs;
    private final ContractRepository contracts;
    private final OutboxRepository outbox;
    private final PriceRepository prices;
    private final PolicyRepository policies;
    private final ReferenceRepository ref;
    private final ChangeRequestService crService;
    private final NamedParameterJdbcTemplate jdbc;
    private final MeterRegistry registry;
    private final Clock clock;
    private final ZoneId zone;

    public ReportService(AuditRepository audit, ChangeRequestRepository crs, ContractRepository contracts, OutboxRepository outbox,
                         PriceRepository prices, PolicyRepository policies, ReferenceRepository ref, ChangeRequestService crService,
                         NamedParameterJdbcTemplate jdbc, MeterRegistry registry, Clock clock, PricingProperties props) {
        this.audit = audit;
        this.crs = crs;
        this.contracts = contracts;
        this.outbox = outbox;
        this.prices = prices;
        this.policies = policies;
        this.ref = ref;
        this.crService = crService;
        this.jdbc = jdbc;
        this.registry = registry;
        this.clock = clock;
        this.zone = props.zone();
    }

    public Map<String, Object> dashboard() {
        Instant now = clock.instant();
        Instant startOfDay = now.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
        Map<String, Object> d = new LinkedHashMap<>();
        int today = audit.count("ACTIVATE", startOfDay);
        int week = audit.count("ACTIVATE", startOfDay.minus(7, ChronoUnit.DAYS)) - today;
        d.put("activationsToday", today);
        d.put("activations7dAvg", BigDecimal.valueOf(week / 7.0).setScale(1, RoundingMode.HALF_UP));

        int sla = policies.slaHours();
        Integer breaches = jdbc.queryForObject("SELECT count(*) FROM pricing.change_request WHERE status = 'SUBMITTED' AND submitted_at < :t",
                new MapSqlParameterSource("t", Db.ts(now.minus(sla, ChronoUnit.HOURS))), Integer.class);
        d.put("pendingApprovals", crs.countByStatus("SUBMITTED"));
        d.put("slaBreaches", breaches == null ? 0 : breaches);
        d.put("slaHours", sla);

        List<Map<String, Object>> g = crs.guardrailCounts(now.minus(24, ChronoUnit.HOURS));
        Map<String, Long> blocks = new LinkedHashMap<>();
        long blockTotal = 0;
        for (Map<String, Object> r : g) {
            if ("BLOCK".equals(r.get("result"))) {
                long n = ((Number) r.get("n")).longValue();
                blocks.merge(String.valueOf(r.get("code")), n, Long::sum);
                blockTotal += n;
            }
        }
        d.put("guardrailBlocks24h", blockTotal);
        d.put("guardrailBlocksByCode", blocks);

        Timer t = registry.find("pricing.resolve.latency").timer();
        if (t != null && t.count() > 0) {
            for (ValueAtPercentile p : t.takeSnapshot().percentileValues()) {
                if (Math.abs(p.percentile() - 0.99) < 1e-6) d.put("resolveP99Ms", BigDecimal.valueOf(p.value(TimeUnit.MILLISECONDS)).setScale(2, RoundingMode.HALF_UP));
            }
            d.put("resolveCalls", t.count());
        }

        Map<Instant, Long> byHour = new LinkedHashMap<>();
        for (Map<String, Object> r : audit.countsByHour("ACTIVATE", now.minus(24, ChronoUnit.HOURS))) {
            byHour.put(((Timestamp) r.get("hour")).toInstant(), ((Number) r.get("n")).longValue());
        }
        List<Map<String, Object>> hours = new ArrayList<>();
        Instant h0 = now.truncatedTo(ChronoUnit.HOURS).minus(23, ChronoUnit.HOURS);
        for (int i = 0; i < 24; i++) {
            Instant h = h0.plus(i, ChronoUnit.HOURS);
            hours.add(Map.of("hour", h.toString(), "count", byHour.getOrDefault(h, 0L)));
        }
        d.put("activationsByHour", hours);

        List<Map<String, Object>> attention = new ArrayList<>();
        for (var c : crService.list("SUBMITTED", null, 50, 0)) {
            if (Boolean.TRUE.equals(c.slaBreached()))
                attention.add(Map.of("kind", "SLA", "text", c.id() + " waiting " + c.waitingHours() + " h for " + String.join(" + ", c.pendingApprovals()), "link", "/change-requests/" + c.id()));
        }
        for (Map<String, Object> w : crs.warnLinesInSubmitted())
            attention.add(Map.of("kind", "WARN", "text", w.get("crId") + " line " + w.get("lineNo") + ": " + w.get("message") + " (" + w.get("sku") + ")", "link", "/change-requests/" + w.get("crId")));
        int expiring = contracts.list(null, 30, now.atZone(zone).toLocalDate()).size();
        if (expiring > 0) attention.add(Map.of("kind", "Expiring", "text", expiring + " contract(s) expire in < 30 days", "link", "/contracts"));
        Map<String, Object> ob = outbox.stats();
        long pending = ((Number) ob.get("pending")).longValue();
        long oldest = ((Number) ob.get("oldestPendingSeconds")).longValue();
        if (oldest > 120) attention.add(Map.of("kind", "Outbox", "text", pending + " event(s) pending, oldest " + oldest + " s (E-11)", "link", "/audit"));
        d.put("attention", attention);
        d.put("recent", crService.list(null, null, 8, 0));
        d.put("outbox", ob);
        return d;
    }

    /** FR-057: page of price-changed events after the opaque cursor. */
    public Map<String, Object> priceChanges(String zoneCode, String since, int limit) {
        var z = ref.zone(zoneCode).orElseThrow(() -> ApiException.badRequest("ZONE_UNKNOWN", "Unknown zone " + zoneCode));
        long after = 0;
        if (since != null && !since.isBlank()) {
            try {
                after = Long.parseLong(new String(java.util.Base64.getUrlDecoder().decode(since)));
            } catch (Exception e) {
                throw ApiException.badRequest("CURSOR_INVALID", "Cursor is not valid");
            }
        }
        var rows = outbox.priceChanges(z.code(), z.country(), after, Math.max(1, Math.min(limit, 5000)));
        List<Object> items = new ArrayList<>();
        long last = after;
        for (var r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            if (r.payload() instanceof Map<?, ?> p) p.forEach((k, v) -> m.put(String.valueOf(k), v));
            m.put("sequence", r.id());
            items.add(m);
            last = r.id();
        }
        String next = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(String.valueOf(last).getBytes());
        return Map.of("items", items, "nextCursor", next);
    }

    /** FR-072 Omnibus prior price for (SKU, zone, channel, date). */
    public Map<String, Object> omnibus(String sku, String zoneCode, String channel, LocalDate date) {
        BigDecimal v = jdbc.queryForObject("SELECT pricing.fn_lowest_prior_30d(:s, :z, :c, :d)",
                new MapSqlParameterSource("s", sku).addValue("z", zoneCode).addValue("c", channel).addValue("d", java.sql.Date.valueOf(date)), BigDecimal.class);
        String currency = ref.zone(zoneCode).map(z -> z.currency()).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sku", sku);
        out.put("zone", zoneCode);
        out.put("channel", channel);
        out.put("date", date.toString());
        out.put("lowestPrior30d", v == null ? null : Map.of("amount", v.setScale(2, RoundingMode.HALF_UP).toPlainString(), "currency", currency));
        out.put("windowStart", date.minusDays(30).toString());
        out.put("windowEnd", date.minusDays(1).toString());
        return out;
    }

    /** FR-073: price changes by day as CSV. */
    public String priceChangesCsv(LocalDate from, LocalDate to) {
        StringBuilder sb = new StringBuilder("effective_from,sku,price_list,zone,channel,type,amount,currency,status,change_request\n");
        for (var p : prices.changesBetween(from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant())) {
            sb.append(p.effectiveFrom().atZone(zone).toLocalDateTime()).append(',').append(p.sku()).append(',').append(p.priceListCode()).append(',')
                    .append(p.zone() == null ? p.country() : p.zone()).append(',').append(p.channel()).append(',').append(p.listType()).append(',')
                    .append(p.amount().setScale(2, RoundingMode.HALF_UP).toPlainString()).append(',').append(p.currency()).append(',')
                    .append(p.status()).append(',').append(p.changeRequestId() == null ? "" : p.changeRequestId()).append('\n');
        }
        return sb.toString();
    }
}
