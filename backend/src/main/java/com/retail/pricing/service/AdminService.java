package com.retail.pricing.service;

import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.ScopeType;
import com.retail.pricing.domain.workflow.ApprovalMatrix;
import com.retail.pricing.repo.AuditRepository;
import com.retail.pricing.repo.OutboxRepository;
import com.retail.pricing.repo.PolicyRepository;
import com.retail.pricing.repo.UserRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.dto.Dtos.ApprovalMatrixDto;
import com.retail.pricing.web.dto.Dtos.GuardrailPolicyDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Administration (FR-080…FR-082) and audit queries (FR-070). */
@Service
public class AdminService {

    private final PolicyRepository policies;
    private final AuditRepository auditRepo;
    private final OutboxRepository outbox;
    private final UserRepository users;
    private final AuditService audit;
    private final Clock clock;

    public AdminService(PolicyRepository policies, AuditRepository auditRepo, OutboxRepository outbox, UserRepository users,
                        AuditService audit, Clock clock) {
        this.policies = policies;
        this.auditRepo = auditRepo;
        this.outbox = outbox;
        this.users = users;
        this.audit = audit;
        this.clock = clock;
    }

    public List<GuardrailPolicyDto> listPolicies() {
        return policies.all().stream().map(p -> new GuardrailPolicyDto(p.id(), p.type().name(), p.scopeType().name(), p.scopeValue(),
                p.params(), p.mode(), p.effectiveFrom(), p.createdBy())).toList();
    }

    /** A new policy row is effective-dated; the latest effective one for the same scope wins (FR-032). */
    @Transactional
    public GuardrailPolicyDto createPolicy(GuardrailPolicyDto in) {
        CurrentUser u = admin();
        PolicyType type;
        ScopeType scope;
        try {
            type = PolicyType.valueOf(in.type());
            scope = ScopeType.valueOf(in.scopeType());
        } catch (Exception e) {
            throw ApiException.badRequest("VALIDATION_FAILED", "Unknown type or scopeType");
        }
        if (scope != ScopeType.GLOBAL && (in.scopeValue() == null || in.scopeValue().isBlank()))
            throw ApiException.badRequest("VALIDATION_FAILED", "scopeValue is required for " + scope);
        Instant from = in.effectiveFrom() == null ? clock.instant() : in.effectiveFrom();
        String mode = in.mode() != null ? in.mode() : switch (type) {
            case MRP_CEILING -> "BLOCK";
            case MIN_MARGIN -> "BLOCK (WARN for markdown)";
            case MAX_CHANGE -> "WARN / BLOCK";
            case PRICE_ENDING -> "SUGGEST";
            default -> "WARN";
        };
        GuardrailPolicy p = new GuardrailPolicy(null, type, scope, scope == ScopeType.GLOBAL ? null : in.scopeValue().trim(),
                in.params() == null ? Map.of() : in.params(), mode, from, u.username());
        long id = policies.insert(p);
        audit.record("CREATE", "GuardrailPolicy", String.valueOf(id), null,
                "Guardrail " + type + " " + scope + (p.scopeValue() != null ? " " + p.scopeValue() : "") + " " + p.params(), null, p.params());
        return new GuardrailPolicyDto(id, type.name(), scope.name(), p.scopeValue(), p.params(), mode, from, u.username());
    }

    public ApprovalMatrixDto matrix() {
        ApprovalMatrix m = policies.approvalMatrix();
        return new ApprovalMatrixDto(m.autoMaxPct(), m.autoMaxLines(), m.pmMaxPct(), m.pmMaxLines(), policies.slaHours());
    }

    @Transactional
    public ApprovalMatrixDto updateMatrix(ApprovalMatrixDto in) {
        admin();
        ApprovalMatrixDto before = matrix();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("autoMaxPct", in.autoMaxPct() != null ? in.autoMaxPct() : before.autoMaxPct());
        m.put("autoMaxLines", in.autoMaxLines() != null ? in.autoMaxLines() : before.autoMaxLines());
        m.put("pmMaxPct", in.pmMaxPct() != null ? in.pmMaxPct() : before.pmMaxPct());
        m.put("pmMaxLines", in.pmMaxLines() != null ? in.pmMaxLines() : before.pmMaxLines());
        policies.putSetting("approval.matrix", m);
        if (in.slaHours() != null) policies.putSetting("approval.slaHours", in.slaHours());
        ApprovalMatrixDto after = matrix();
        audit.record("UPDATE", "ApprovalMatrix", "approval.matrix", null, "Approval matrix updated", before, after);
        return after;
    }

    public List<Map<String, Object>> users() {
        return users.listWithLogin();
    }

    public List<AuditRepository.AuditRow> audit(String entityType, String entityId, String actor, String action, String crId, Integer days, int limit) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.AUDITOR, CurrentUser.ADMIN, CurrentUser.APPROVER, CurrentUser.ANALYST))
            throw ApiException.forbidden("Not allowed to read the audit log");
        Instant since = clock.instant().minus(days == null ? 7 : days, ChronoUnit.DAYS);
        return auditRepo.search(entityType, entityId, actor, action, crId, since, limit);
    }

    public Map<String, Object> verifyAudit() {
        Long broken = auditRepo.verifyChain();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("verified", broken == null);
        if (broken != null) m.put("firstBrokenId", broken);
        m.put("checkedAt", clock.instant().toString());
        return m;
    }

    public Map<String, Object> outbox(String filter) {
        return Map.of("stats", outbox.stats(), "items", outbox.recent(filter, 100));
    }

    @Transactional
    public void replay(long id) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.OPS, CurrentUser.ADMIN)) throw ApiException.forbidden("Requires pricing.ops");
        outbox.replay(id);
        audit.record("REPLAY", "Outbox", String.valueOf(id), null, "Outbox event " + id + " queued for re-publication", null, null);
    }

    private static CurrentUser admin() {
        CurrentUser u = UserContext.user();
        if (!u.hasRole(CurrentUser.ADMIN)) throw ApiException.forbidden("Requires pricing.admin");
        return u;
    }
}
