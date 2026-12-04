package com.retail.pricing.publisher;

import com.retail.pricing.repo.OutboxRepository;
import com.retail.pricing.repo.OutboxRepository.OutboxRow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Outbox relay (ADR-003): polls unpublished rows with FOR UPDATE SKIP LOCKED, publishes them as CloudEvents and
 * marks them published after the sink acknowledges. Failures stay in the outbox and are retried (E-11).
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final EventSink sink;
    private final TransactionTemplate tx;
    private final Counter published;
    private final Counter failed;

    public OutboxRelay(OutboxRepository outbox, EventSink sink, PlatformTransactionManager txm, MeterRegistry registry) {
        this.outbox = outbox;
        this.sink = sink;
        this.tx = new TransactionTemplate(txm);
        this.published = Counter.builder("pricing.outbox.published").register(registry);
        this.failed = Counter.builder("pricing.outbox.failed").register(registry);
    }

    @Scheduled(fixedDelayString = "${pricing.scheduler.outbox-interval-ms:2000}", initialDelay = 3000)
    public void relay() {
        try {
            tx.executeWithoutResult(s -> {
                List<OutboxRow> rows = outbox.lockUnpublished(200);
                for (OutboxRow r : rows) {
                    try {
                        sink.publish(r.eventType(), r.aggregateKey(), cloudEvent(r));
                        outbox.markPublished(r.id());
                        published.increment();
                    } catch (Exception e) {
                        outbox.markFailed(r.id(), e.getMessage());
                        failed.increment();
                        log.warn("Publishing outbox {} failed: {}", r.id(), e.getMessage());
                        break; // keep per-key ordering: stop the batch at the first failure
                    }
                }
            });
        } catch (Exception e) {
            log.error("Outbox relay pass failed", e);
        }
    }

    static Map<String, Object> cloudEvent(OutboxRow r) {
        Map<String, Object> ce = new LinkedHashMap<>();
        ce.put("specversion", "1.0");
        ce.put("id", r.eventId().toString());
        ce.put("source", "/pricing/price-publisher");
        ce.put("type", "com.retail." + r.eventType());
        ce.put("subject", r.aggregateKey());
        ce.put("time", r.createdAt().toString());
        ce.put("datacontenttype", "application/json");
        ce.put("sequence", r.id());
        ce.put("data", r.payload());
        return ce;
    }
}
