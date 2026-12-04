package com.retail.pricing.publisher;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.workflow.CrStatus;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.ContractRepository;
import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.repo.PriceRepository;
import com.retail.pricing.repo.PriceRepository.PriceRow;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.service.AuditService;
import com.retail.pricing.service.CacheEvictor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;

/**
 * price-publisher (FR-060…FR-063): activates SCHEDULED prices at effective_from and expires ACTIVE prices at
 * effective_to. Each state change writes the audit log and the outbox in the same transaction. Batches use
 * FOR UPDATE SKIP LOCKED so several pods can run this without double activation.
 */
@Component
public class ActivationScheduler {

    private static final Logger log = LoggerFactory.getLogger(ActivationScheduler.class);
    private static final CurrentUser SCHEDULER = new CurrentUser("scheduler", "Scheduler", "system", Set.of(), Set.of(), List.of("*"), List.of("*"));

    private final PriceRepository prices;
    private final ChangeRequestRepository crs;
    private final ContractRepository contracts;
    private final ReferenceRepository ref;
    private final JobRepository jobs;
    private final AuditService audit;
    private final CacheEvictor cache;
    private final Clock clock;
    private final PricingProperties props;
    private final TransactionTemplate tx;
    private final ReentrantLock lock = new ReentrantLock();

    public ActivationScheduler(PriceRepository prices, ChangeRequestRepository crs, ContractRepository contracts, ReferenceRepository ref,
                               JobRepository jobs, AuditService audit, CacheEvictor cache, Clock clock, PricingProperties props,
                               PlatformTransactionManager txm) {
        this.prices = prices;
        this.crs = crs;
        this.contracts = contracts;
        this.ref = ref;
        this.jobs = jobs;
        this.audit = audit;
        this.cache = cache;
        this.clock = clock;
        this.props = props;
        this.tx = new TransactionTemplate(txm);
        // tick() may be called from an afterCommit callback: always start a fresh transaction
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelayString = "${pricing.scheduler.activation-interval-ms:15000}", initialDelay = 5000)
    public void scheduled() {
        tick();
    }

    /** One activation/expiry pass. Safe to call concurrently (in-process lock + SKIP LOCKED across pods). */
    public void tick() {
        if (!lock.tryLock()) return;
        try {
            UserContext.runAs(SCHEDULER, () -> {
                int n;
                do {
                    n = tx.execute(s -> activateBatch());
                } while (n == 500);
                do {
                    n = tx.execute(s -> expireBatch());
                } while (n == 500);
                tx.executeWithoutResult(s -> publishCompletedCrs());
                tx.executeWithoutResult(s -> deriveContracts());
            });
        } catch (Exception e) {
            log.error("Activation pass failed", e);
        } finally {
            lock.unlock();
        }
    }

    private int activateBatch() {
        Instant now = clock.instant();
        List<PriceRow> due = prices.lockDueActivations(now, 500);
        Map<String, Map<String, Set<String>>> labelsByStore = new TreeMap<>(); // store -> date -> skus
        for (PriceRow p : due) {
            prices.setStatus(p.id(), "ACTIVE");
            BigDecimal previous = prices.predecessorAmount(p).orElse(null);
            String zoneKey = p.zone() == null ? p.country() : p.zone();
            Map<String, Object> payload = event(p, previous, "ACTIVATED");
            audit.emit(AuditService.PRICE_CHANGED, p.sku() + ":" + zoneKey, p.zone(), payload);
            audit.record("ACTIVATE", "Price", p.id().toString(), p.changeRequestId(),
                    "Price " + p.sku() + " " + zoneKey + " " + p.channel() + " " + money(previous, p.currency()) + " → " + money(p.amount(), p.currency())
                            + (p.promoType() != null ? " (" + p.promoType() + ")" : ""),
                    previous == null ? null : Map.of("amount", previous.toPlainString()), Map.of("amount", p.amount().toPlainString(), "status", "ACTIVE"));
            cache.sku(p.sku(), p.uom());
            if (("STORE".equals(p.channel()) || "ALL".equals(p.channel())) && p.zone() != null) {
                String day = p.effectiveFrom().atZone(props.zone()).toLocalDate().toString();
                for (String store : ref.storesInZone(p.zone())) {
                    labelsByStore.computeIfAbsent(store, k -> new TreeMap<>()).computeIfAbsent(day, k -> new TreeSet<>()).add(p.sku());
                }
            }
        }
        // FR-063: one label-print request per store and effective date
        labelsByStore.forEach((store, byDay) -> byDay.forEach((day, skus) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("storeId", store);
            payload.put("effectiveDate", day);
            payload.put("skus", List.copyOf(skus));
            payload.put("reason", "PRICE_CHANGE");
            audit.emit(AuditService.LABEL_PRINT, store + ":" + day, null, payload);
        }));
        if (!due.isEmpty()) log.info("Activated {} price(s)", due.size());
        return due.size();
    }

    private int expireBatch() {
        Instant now = clock.instant();
        List<PriceRow> due = prices.lockDueExpiries(now, 500);
        for (PriceRow p : due) {
            String status = p.supersededBy() != null ? "SUPERSEDED" : "EXPIRED";
            prices.setStatus(p.id(), status);
            String zoneKey = p.zone() == null ? p.country() : p.zone();
            if (p.supersededBy() == null) {
                // only a real expiry changes the effective price; a superseded one is covered by its successor's event
                audit.emit(AuditService.PRICE_CHANGED, p.sku() + ":" + zoneKey, p.zone(), event(p, p.amount(), "EXPIRED"));
            }
            audit.record(status.equals("EXPIRED") ? "EXPIRE" : "SUPERSEDE", "Price", p.id().toString(), p.changeRequestId(),
                    "Price " + p.sku() + " " + zoneKey + " " + money(p.amount(), p.currency()) + " " + status.toLowerCase(), null, Map.of("status", status));
            cache.sku(p.sku(), p.uom());
        }
        return due.size();
    }

    private void publishCompletedCrs() {
        for (var c : crs.list(CrStatus.SCHEDULED.name(), null, 200, 0)) {
            if (prices.countScheduledForCr(c.id()) == 0) {
                crs.updateHeader(c, CrStatus.PUBLISHED, c.version());
                audit.record("PUBLISH", "ChangeRequest", c.id(), c.id(), "SCHEDULED → PUBLISHED (" + c.lineCount() + " price(s) active)", null, null);
            }
        }
    }

    private void deriveContracts() {
        LocalDate today = clock.instant().atZone(props.zone()).toLocalDate();
        for (var c : contracts.deriveStatuses(today)) {
            audit.record("STATUS", "Contract", c.id(), null, "Contract " + c.id() + " → " + c.status(), null, Map.of("status", c.status()));
            audit.emit(AuditService.CONTRACT_CHANGED, c.accountId(), null, Map.of("contractId", c.id(), "accountId", c.accountId(), "status", c.status()));
            cache.account(c.accountId());
        }
    }

    private static Map<String, Object> event(PriceRow p, BigDecimal previous, String change) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sku", p.sku());
        m.put("zone", p.zone());
        m.put("country", p.country());
        m.put("channel", p.channel());
        m.put("priceListCode", p.priceListCode());
        m.put("priceType", p.listType());
        m.put("uom", p.uom());
        m.put("change", change);
        m.put("amount", Map.of("amount", p.amount().setScale(2, RoundingMode.HALF_UP).toPlainString(), "currency", p.currency()));
        if (previous != null) m.put("previousAmount", Map.of("amount", previous.setScale(2, RoundingMode.HALF_UP).toPlainString(), "currency", p.currency()));
        m.put("effectiveFrom", p.effectiveFrom().toString());
        if (p.effectiveTo() != null) m.put("effectiveTo", p.effectiveTo().toString());
        if (p.changeRequestId() != null) m.put("changeRequestId", p.changeRequestId());
        if (p.promoType() != null) m.put("reason", p.promoType());
        m.put("priceId", p.id().toString());
        return m;
    }

    private static String money(BigDecimal v, String currency) {
        if (v == null) return "—";
        String sym = switch (currency) { case "INR" -> "₹"; case "USD" -> "$"; case "EUR" -> "€"; default -> currency + " "; };
        return sym + v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** Hourly housekeeping (DB design §5): idempotency keys older than 24 h. */
    @Scheduled(cron = "0 7 * * * *")
    public void housekeeping() {
        int n = jobs.purgeKeys(clock.instant().minus(24, ChronoUnit.HOURS));
        if (n > 0) log.info("Purged {} idempotency keys", n);
    }
}
