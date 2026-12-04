package com.retail.pricing.service;

import com.retail.pricing.repo.AuditRepository;
import com.retail.pricing.repo.OutboxRepository;
import com.retail.pricing.security.UserContext;
import org.springframework.stereotype.Service;

/**
 * Writes audit records (FR-070) and outbox events (FR-061). Both must be called inside the caller's transaction so
 * the state change, the audit row and the event commit or roll back together.
 */
@Service
public class AuditService {

    public static final String PRICE_CHANGED = "pricing.price-changed.v1";
    public static final String PRICE_SCHEDULED = "pricing.price-scheduled.v1";
    public static final String LABEL_PRINT = "pricing.label-print-requested.v1";
    public static final String CONTRACT_CHANGED = "pricing.contract-changed.v1";

    private final AuditRepository audit;
    private final OutboxRepository outbox;

    public AuditService(AuditRepository audit, OutboxRepository outbox) {
        this.audit = audit;
        this.outbox = outbox;
    }

    public void record(String action, String entityType, String entityId, String crId, String summary, Object before, Object after) {
        audit.insert(UserContext.actorOrSystem(), action, entityType, entityId, crId, summary, before, after,
                UserContext.clientIp(), UserContext.requestId());
    }

    public void emit(String eventType, String key, String zone, Object payload) {
        outbox.insert(eventType, key, zone, payload);
    }
}
