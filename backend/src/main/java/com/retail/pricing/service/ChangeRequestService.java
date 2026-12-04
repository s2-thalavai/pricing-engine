package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.DomainException;
import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.CheckResult;
import com.retail.pricing.domain.guardrail.PolicyResolver;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.resolution.PriceBook;
import com.retail.pricing.domain.workflow.ApprovalMatrix;
import com.retail.pricing.domain.workflow.CrStatus;
import com.retail.pricing.publisher.ActivationScheduler;
import com.retail.pricing.repo.AuditRepository;
import com.retail.pricing.repo.ChangeRequestRepository;
import com.retail.pricing.repo.ChangeRequestRepository.ApprovalRow;
import com.retail.pricing.repo.ChangeRequestRepository.CrRow;
import com.retail.pricing.repo.ChangeRequestRepository.LineRow;
import com.retail.pricing.repo.JobRepository;
import com.retail.pricing.repo.PolicyRepository;
import com.retail.pricing.repo.PriceRepository;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.service.LineValidator.Draft;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.dto.Dtos.ActivityDto;
import com.retail.pricing.web.dto.Dtos.ApprovalDto;
import com.retail.pricing.web.dto.Dtos.ChangeRequestCreate;
import com.retail.pricing.web.dto.Dtos.ChangeRequestDto;
import com.retail.pricing.web.dto.Dtos.CheckDto;
import com.retail.pricing.web.dto.Dtos.CrLineDto;
import com.retail.pricing.web.dto.Dtos.CrLineInput;
import com.retail.pricing.web.dto.Dtos.TierDto;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** Change-request workflow (FR-019, FR-020, FR-030…FR-036, FRD §8). */
@Service
public class ChangeRequestService {

    private static final Set<String> REASONS = Set.of("COST_CHANGE", "COMPETITIVE", "PROMO", "MARKDOWN", "CLEARANCE", "CORRECTION", "NEW_ITEM");

    private final ChangeRequestRepository crs;
    private final PriceRepository prices;
    private final ReferenceRepository ref;
    private final PolicyRepository policies;
    private final AuditRepository auditRepo;
    private final JobRepository jobs;
    private final LineValidator validator;
    private final AuditService audit;
    private final CacheEvictor cache;
    private final PriceBook book;
    private final ActivationScheduler activation;
    private final Clock clock;
    private final PricingProperties props;
    private final TransactionTemplate serializable;
    private final TransactionTemplate tx;

    public ChangeRequestService(ChangeRequestRepository crs, PriceRepository prices, ReferenceRepository ref, PolicyRepository policies,
                                AuditRepository auditRepo, JobRepository jobs, LineValidator validator, AuditService audit, CacheEvictor cache,
                                PriceBook book, ActivationScheduler activation, Clock clock, PricingProperties props,
                                PlatformTransactionManager txm) {
        this.crs = crs;
        this.prices = prices;
        this.ref = ref;
        this.policies = policies;
        this.auditRepo = auditRepo;
        this.jobs = jobs;
        this.validator = validator;
        this.audit = audit;
        this.cache = cache;
        this.book = book;
        this.activation = activation;
        this.clock = clock;
        this.props = props;
        this.tx = new TransactionTemplate(txm);
        this.serializable = new TransactionTemplate(txm);
        this.serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    }

    // =====================================================================================================  queries

    public List<ChangeRequestDto> list(String status, String createdBy, int pageSize, int offset) {
        int sla = policies.slaHours();
        return crs.list(status, createdBy, pageSize, offset).stream().map(c -> toDto(c, null, crs.approvals(c.id()), null, sla)).toList();
    }

    public ChangeRequestDto get(String id) {
        CrRow c = crs.find(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        return full(c);
    }

    private ChangeRequestDto full(CrRow c) {
        List<ActivityDto> activity = auditRepo.search(null, null, null, null, c.id(), Instant.EPOCH, 100).stream()
                .map(a -> new ActivityDto(a.at(), a.actor(), a.action(), a.summary())).toList();
        return toDto(c, crs.lines(c.id()), crs.approvals(c.id()), activity, policies.slaHours());
    }

    // =====================================================================================================  authoring

    @Transactional
    public ChangeRequestDto create(ChangeRequestCreate req) {
        CurrentUser u = UserContext.user();
        requireRole(u, CurrentUser.ANALYST);
        if (!REASONS.contains(req.reasonCode())) throw ApiException.badRequest("VALIDATION_FAILED", "Unknown reasonCode " + req.reasonCode());
        String id = crs.nextId(YearMonth.now(clock.withZone(props.zone())));
        crs.insert(id, req.title().trim(), req.description(), req.reasonCode(), u.username(), null);
        audit.record("CREATE", "ChangeRequest", id, id, u.username() + " created", null, Map.of("title", req.title(), "reasonCode", req.reasonCode()));
        return get(id);
    }

    @Transactional
    public ChangeRequestDto addLines(String id, String ifMatch, List<CrLineInput> inputs) {
        CurrentUser u = UserContext.user();
        CrRow c = editable(id, ifMatch, u);
        List<LineRow> existing = crs.lines(id);
        List<Draft> drafts = new ArrayList<>(existing.stream().map(LineValidator::fromRow).toList());
        int next = crs.maxLineNo(id);
        List<Draft> added = new ArrayList<>();
        for (CrLineInput in : inputs) {
            Draft d = validator.parse(++next, in);
            added.add(d);
            drafts.add(d);
        }
        PolicyResolver pr = validator.policyResolver();
        int warn = 0, block = 0;
        for (Draft d : added) {
            LineRow row = validator.validate(id, d, c.reasonCode(), u, drafts, pr, c.rollbackOf() != null);
            crs.upsertLine(row);
            if ("BLOCK".equals(row.worstResult())) block++;
            else if ("WARN".equals(row.worstResult())) warn++;
        }
        CrRow updated = recompute(c);
        crs.updateHeader(updated, CrStatus.DRAFT, c.version());
        audit.record("ADD_LINES", "ChangeRequest", id, id, added.size() + " line(s) added"
                + (block + warn > 0 ? " · validation: " + (block > 0 ? block + " BLOCK " : "") + (warn > 0 ? warn + " WARN" : "") : ""), null, null);
        return get(id);
    }

    @Transactional
    public ChangeRequestDto updateLine(String id, int lineNo, String ifMatch, CrLineInput in) {
        CurrentUser u = UserContext.user();
        CrRow c = editable(id, ifMatch, u);
        List<LineRow> rows = crs.lines(id);
        LineRow old = rows.stream().filter(r -> r.lineNo() == lineNo).findFirst().orElseThrow(() -> ApiException.notFound("Line " + lineNo));
        CrLineInput merged = new CrLineInput(
                in.priceListCode() != null ? in.priceListCode() : old.priceListCode(),
                in.sku() != null ? in.sku() : old.sku(),
                in.uom() != null ? in.uom() : old.uom(),
                in.amount() != null ? in.amount() : plain(old.amount()),
                in.effectiveFrom() != null ? in.effectiveFrom() : (old.effectiveNow() ? "NOW" : str(old.effectiveFrom())),
                in.effectiveTo() != null ? in.effectiveTo() : str(old.effectiveTo()),
                in.tiers() != null ? in.tiers() : tiers(old),
                in.tierMode() != null ? in.tierMode() : old.tierMode(),
                in.promoEventId() != null ? in.promoEventId() : old.promoEventId());
        Draft d = validator.parse(lineNo, merged);
        List<Draft> drafts = new ArrayList<>(rows.stream().filter(r -> r.lineNo() != lineNo).map(LineValidator::fromRow).toList());
        drafts.add(d);
        LineRow row = validator.validate(id, d, c.reasonCode(), u, drafts, validator.policyResolver(), c.rollbackOf() != null);
        crs.upsertLine(row);
        crs.updateHeader(recompute(c), CrStatus.DRAFT, c.version());
        String summary = "Line " + lineNo + " " + (Objects.equals(old.amount(), row.amount()) ? "updated" :
                "corrected " + plain(old.amount()) + " → " + plain(row.amount())) + " (" + row.worstResult() + ")";
        audit.record("UPDATE_LINE", "ChangeRequest", id, id, summary, java.util.Collections.singletonMap("amount", plain(old.amount())),
                java.util.Collections.singletonMap("amount", plain(row.amount())));
        return get(id);
    }

    @Transactional
    public ChangeRequestDto deleteLine(String id, int lineNo, String ifMatch) {
        CurrentUser u = UserContext.user();
        CrRow c = editable(id, ifMatch, u);
        crs.deleteLine(id, lineNo);
        crs.updateHeader(recompute(c), CrStatus.DRAFT, c.version());
        audit.record("DELETE_LINE", "ChangeRequest", id, id, "Line " + lineNo + " removed", null, null);
        return get(id);
    }

    /** FR-021: accept the ENDING_SUGGESTED value on every (or the selected) line. */
    @Transactional
    public ChangeRequestDto applyEnding(String id, String ifMatch, List<Integer> lineNos) {
        CurrentUser u = UserContext.user();
        CrRow c = editable(id, ifMatch, u);
        List<LineRow> rows = crs.lines(id);
        List<Draft> drafts = new ArrayList<>(rows.stream().map(LineValidator::fromRow).toList());
        PolicyResolver pr = validator.policyResolver();
        int changed = 0;
        for (LineRow r : rows) {
            if (lineNos != null && !lineNos.isEmpty() && !lineNos.contains(r.lineNo())) continue;
            Optional<String> suggestion = r.checks().stream().filter(k -> "ENDING_SUGGESTED".equals(k.code()))
                    .map(k -> k.message().replace("suggest ", "")).findFirst();
            if (suggestion.isEmpty()) continue;
            Draft old = LineValidator.fromRow(r);
            Draft d = new Draft(old.lineNo(), old.priceListCode(), old.sku(), old.uom(), new BigDecimal(suggestion.get()), old.effectiveFrom(),
                    old.effectiveTo(), old.effectiveNow(), old.tierMode(), old.tiers(), old.promoEventId(), false, null, false);
            crs.upsertLine(validator.validate(id, d, c.reasonCode(), u, drafts, pr, false));
            changed++;
        }
        crs.updateHeader(recompute(c), CrStatus.DRAFT, c.version());
        audit.record("APPLY_ENDING", "ChangeRequest", id, id, "Price ending applied to " + changed + " line(s)", null, null);
        return get(id);
    }

    // =====================================================================================================  workflow

    /** FR-031/FR-033: re-validates, blocks on BLOCK lines, evaluates the approval matrix, auto-schedules when allowed. */
    public ChangeRequestDto submit(String id, String ifMatch) {
        CurrentUser u = UserContext.user();
        return retrying(() -> {
            CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
            checkVersion(c, ifMatch);
            if (!c.createdBy().equals(u.username()) && !u.hasRole(CurrentUser.ADMIN))
                throw ApiException.forbidden("Only the creator can submit " + id);
            c.status().requireTransition(CrStatus.SUBMITTED);
            List<LineRow> rows = revalidateAll(c, u);
            if (rows.isEmpty()) throw ApiException.unprocessable("CR_EMPTY", "Add at least one line before submitting");
            CrRow re = recompute(c);
            if (re.blockCount() > 0)
                throw ApiException.unprocessable("CR_HAS_BLOCKING_LINES", re.blockCount() + " line(s) have BLOCK results; fix or remove them (E-15)");
            ApprovalMatrix matrix = policies.approvalMatrix();
            List<String> required = matrix.requiredGroups(re.lineCount(), re.maxAbsChangePct(), re.warnCount(), false);
            CrRow withReq = with(re, required);
            if (required.isEmpty()) {
                crs.updateHeader(withReq, CrStatus.SUBMITTED, c.version());
                audit.record("SUBMIT", "ChangeRequest", id, id, "DRAFT → SUBMITTED (auto-approval: |Δ| ≤ " + matrix.autoMaxPct() + "%, no warnings)", null, null);
                CrRow fresh = crs.find(id).orElseThrow();
                schedule(fresh, crs.lines(id));
                crs.updateHeader(fresh, CrStatus.APPROVED, fresh.version());
                CrRow approved = crs.find(id).orElseThrow();
                crs.updateHeader(approved, CrStatus.SCHEDULED, approved.version());
                audit.record("SCHEDULE", "ChangeRequest", id, id, "Auto-approved and scheduled (BR-12)", null, null);
            } else {
                crs.updateHeader(withReq, CrStatus.SUBMITTED, c.version());
                audit.record("SUBMIT", "ChangeRequest", id, id, "DRAFT → SUBMITTED · requires " + String.join(" + ", required), null,
                        Map.of("requiredApprovals", required));
            }
            return id;
        });
    }

    @Transactional
    public ChangeRequestDto withdraw(String id, String ifMatch) {
        CurrentUser u = UserContext.user();
        CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        checkVersion(c, ifMatch);
        if (!c.createdBy().equals(u.username())) throw ApiException.forbidden("Only the creator can withdraw " + id);
        c.status().requireTransition(CrStatus.DRAFT);
        if (c.status() != CrStatus.SUBMITTED) throw new DomainException("INVALID_STATE_TRANSITION", "Only SUBMITTED requests can be withdrawn");
        crs.updateHeader(withRound(c, c.approvalRound() + 1), CrStatus.DRAFT, c.version());
        audit.record("WITHDRAW", "ChangeRequest", id, id, "SUBMITTED → DRAFT (withdrawn)", null, null);
        return get(id);
    }

    /** FR-034 maker-checker + BR-12 groups. When the last required group approves, the CR is scheduled. */
    public ChangeRequestDto approve(String id, String ifMatch, String comment) {
        CurrentUser u = UserContext.user();
        return retrying(() -> {
            CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
            checkVersion(c, ifMatch);
            requireRole(u, CurrentUser.APPROVER);
            if (c.status() != CrStatus.SUBMITTED) c.status().requireTransition(CrStatus.APPROVED);
            if (c.createdBy().equals(u.username()))
                throw new DomainException("SOD_VIOLATION", "You created " + id + " and cannot approve it (BR-13)");
            List<ApprovalRow> round = crs.approvals(id).stream().filter(a -> a.round() == c.approvalRound()).toList();
            if (round.stream().anyMatch(a -> a.decidedBy().equals(u.username())))
                throw new DomainException("SOD_VIOLATION", "You already approved " + id + " in another role (FR-034)");
            List<String> pending = c.requiredApprovals().stream()
                    .filter(g -> round.stream().noneMatch(a -> a.group().equals(g) && "APPROVED".equals(a.decision()))).toList();
            String group = pending.stream().filter(u.approverGroups()::contains).findFirst()
                    .orElseThrow(() -> ApiException.forbidden("None of your approver groups " + u.approverGroups() + " is pending on " + id
                            + " (pending: " + pending + ")"));
            crs.insertApproval(id, group, u.username(), "APPROVED", comment, c.approvalRound());
            audit.record("APPROVE", "ChangeRequest", id, id, "Approved as " + group + (comment != null && !comment.isBlank() ? ": " + comment : ""), null, null);
            if (pending.size() == 1) {
                crs.updateHeader(c, CrStatus.APPROVED, c.version());
                CrRow approved = crs.find(id).orElseThrow();
                schedule(approved, crs.lines(id));
                crs.updateHeader(approved, CrStatus.SCHEDULED, approved.version());
                audit.record("SCHEDULE", "ChangeRequest", id, id, "APPROVED → SCHEDULED", null, null);
            } else {
                crs.updateHeader(c, CrStatus.SUBMITTED, c.version()); // bump version / ETag
            }
            return id;
        });
    }

    @Transactional
    public ChangeRequestDto reject(String id, String ifMatch, String comment) {
        CurrentUser u = UserContext.user();
        if (comment == null || comment.trim().length() < 5) throw ApiException.badRequest("VALIDATION_FAILED", "A comment of at least 5 characters is required to reject");
        CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        checkVersion(c, ifMatch);
        requireRole(u, CurrentUser.APPROVER);
        c.status().requireTransition(CrStatus.REJECTED);
        if (c.createdBy().equals(u.username())) throw new DomainException("SOD_VIOLATION", "You created " + id + "; withdraw it instead");
        String group = c.requiredApprovals().stream().filter(u.approverGroups()::contains).findFirst()
                .orElseThrow(() -> ApiException.forbidden("You are not a required approver for " + id));
        crs.insertApproval(id, group, u.username(), "REJECTED", comment.trim(), c.approvalRound());
        crs.updateHeader(c, CrStatus.REJECTED, c.version());
        audit.record("REJECT", "ChangeRequest", id, id, "SUBMITTED → REJECTED: " + comment.trim(), null, null);
        return get(id);
    }

    @Transactional
    public ChangeRequestDto revise(String id, String ifMatch) {
        CurrentUser u = UserContext.user();
        CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        checkVersion(c, ifMatch);
        if (!c.createdBy().equals(u.username())) throw ApiException.forbidden("Only the creator can revise " + id);
        if (c.status() != CrStatus.REJECTED) throw new DomainException("INVALID_STATE_TRANSITION", "Only REJECTED requests can be revised");
        crs.updateHeader(withRound(c, c.approvalRound() + 1), CrStatus.DRAFT, c.version());
        audit.record("REVISE", "ChangeRequest", id, id, "REJECTED → DRAFT (round " + (c.approvalRound() + 1) + ")", null, null);
        return get(id);
    }

    /** SCHEDULED → CANCELLED before the first activation: cancel new prices and re-open the truncated ones. */
    @Transactional
    public ChangeRequestDto cancel(String id, String ifMatch) {
        CurrentUser u = UserContext.user();
        CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        checkVersion(c, ifMatch);
        requireRole(u, CurrentUser.APPROVER);
        c.status().requireTransition(CrStatus.CANCELLED);
        List<LineRow> rows = crs.lines(id);
        for (LineRow r : rows) {
            if (r.newPriceId() == null) continue;
            var p = prices.byId(r.newPriceId()).orElseThrow();
            if (!"SCHEDULED".equals(p.status()))
                throw new DomainException("INVALID_STATE_TRANSITION", "Line " + r.lineNo() + " is already " + p.status() + "; use rollback after publication");
        }
        for (LineRow r : rows) {
            if (r.newPriceId() == null) continue;
            prices.cancel(r.newPriceId());
            if (r.previousPriceId() != null) prices.truncate(r.previousPriceId(), null, null);
            cache.sku(r.sku(), r.uom());
        }
        crs.updateHeader(c, CrStatus.CANCELLED, c.version());
        audit.record("CANCEL", "ChangeRequest", id, id, "SCHEDULED → CANCELLED", null, null);
        return get(id);
    }

    /**
     * UC-12 / FR-020: builds a compensating CR that restores the previously effective prices from now. Guardrails run
     * in rollback mode (MRP still blocks). Auto-approved when the requester is an approver.
     */
    public ChangeRequestDto rollback(String id) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.APPROVER, CurrentUser.ANALYST)) throw ApiException.forbidden("Rollback needs pricing.analyst or pricing.approver");
        String newId = retrying(() -> {
            CrRow orig = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
            orig.status().requireTransition(CrStatus.ROLLED_BACK);
            if (orig.rolledBackBy() != null) throw ApiException.conflict("ALREADY_ROLLED_BACK", id + " already has compensating request " + orig.rolledBackBy());
            String rid = crs.nextId(YearMonth.now(clock.withZone(props.zone())));
            crs.insert(rid, "Rollback of " + orig.id() + " · " + orig.title(), "Compensating change request (UC-12)", "CORRECTION", u.username(), orig.id());
            List<Draft> drafts = new ArrayList<>();
            int n = 0;
            for (LineRow l : crs.lines(orig.id())) {
                if (l.newPriceId() == null) continue;
                Optional<PriceRepository.PriceRow> prev = l.previousPriceId() == null ? Optional.empty() : prices.byId(l.previousPriceId());
                if (prev.isPresent()) {
                    var tiers = prices.tiers(prev.get().id());
                    drafts.add(new Draft(++n, l.priceListCode(), l.sku(), l.uom(), prev.get().amount(), clock.instant(), null, true,
                            tiers.isEmpty() ? null : prices.tierMode(prev.get().id()).orElse("VOLUME"), tiers.isEmpty() ? null : tiers,
                            null, false, null, false));
                } else {
                    drafts.add(new Draft(++n, l.priceListCode(), l.sku(), l.uom(), l.amount(), clock.instant(), null, true,
                            null, null, null, false, null, true));
                }
            }
            PolicyResolver pr = validator.policyResolver();
            for (Draft d : drafts) crs.upsertLine(validator.validate(rid, d, "CORRECTION", u, drafts, pr, true));
            CrRow comp = crs.find(rid).orElseThrow();
            CrRow re = recompute(comp);
            audit.record("CREATE", "ChangeRequest", rid, rid, "Compensating request for " + orig.id() + " created by " + u.username(), null, null);
            if (re.blockCount() > 0) {
                crs.updateHeader(re, CrStatus.DRAFT, comp.version());
                audit.record("VALIDATE", "ChangeRequest", rid, rid, re.blockCount() + " BLOCK line(s) in rollback mode; left in DRAFT", null, null);
            } else if (u.hasRole(CurrentUser.APPROVER) && u.approverGroups().contains(ApprovalMatrix.PRICING_MANAGER)) {
                crs.updateHeader(with(re, List.of()), CrStatus.SUBMITTED, comp.version());
                CrRow s = crs.find(rid).orElseThrow();
                crs.updateHeader(s, CrStatus.APPROVED, s.version());
                CrRow a = crs.find(rid).orElseThrow();
                schedule(a, crs.lines(rid));
                crs.updateHeader(a, CrStatus.SCHEDULED, a.version());
                audit.record("SCHEDULE", "ChangeRequest", rid, rid, "Auto-approved rollback (requester is approver) and scheduled", null, null);
            } else {
                crs.updateHeader(with(re, List.of(ApprovalMatrix.PRICING_MANAGER)), CrStatus.SUBMITTED, comp.version());
                audit.record("SUBMIT", "ChangeRequest", rid, rid, "Rollback routed to PRICING_MANAGER", null, null);
            }
            CrRow o2 = crs.find(orig.id()).orElseThrow();
            crs.updateHeader(withRolledBackBy(o2, rid), o2.status(), o2.version());
            audit.record("ROLLBACK_REQUESTED", "ChangeRequest", orig.id(), orig.id(), "Rollback requested via " + rid, null, null);
            return rid;
        }).id();
        return get(newId);
    }

    // =====================================================================================================  scheduling

    /**
     * Approve → schedule (DB design §4): truncate the open-ended price (FR-012), insert the new SCHEDULED price, emit
     * price-scheduled when it starts within 24 h (FR-062). Runs inside the caller's SERIALIZABLE transaction.
     */
    private void schedule(CrRow c, List<LineRow> lines) {
        Instant now = clock.instant();
        boolean rollbackMode = c.rollbackOf() != null;
        boolean activateNow = false;
        for (LineRow l : lines) {
            PriceListInfo pl = ref.priceList(l.priceListCode()).orElseThrow(() -> new DomainException("PL_NOT_FOUND", l.priceListCode()));
            if (l.restoreNone()) {
                for (var live : prices.liveFrom(pl.id(), l.sku(), l.uom(), now)) {
                    if (live.effectiveFrom().isAfter(now)) prices.cancel(live.id());
                    else prices.truncate(live.id(), now, null);
                    audit.record("END_PRICE", "Price", live.id().toString(), c.id(), "Price " + l.sku() + " ended (no previous price to restore)", null, null);
                }
                cache.sku(l.sku(), l.uom());
                activateNow = true;
                continue;
            }
            Instant from = l.effectiveNow() || l.effectiveFrom().isBefore(now) ? now : l.effectiveFrom();
            if (l.effectiveTo() != null && !l.effectiveTo().isAfter(from))
                throw new DomainException("PERIOD_INVALID", "Line " + l.lineNo() + " would end before it starts");
            UUID newId = UUID.randomUUID();
            UUID previous = null;
            if (rollbackMode) {
                for (var live : prices.liveFrom(pl.id(), l.sku(), l.uom(), from)) {
                    if (live.effectiveFrom().isBefore(from)) {
                        prices.truncate(live.id(), from, newId);
                        if (previous == null) previous = live.id();
                    } else prices.cancel(live.id());
                }
            } else {
                var open = prices.openEndedBefore(pl.id(), l.sku(), l.uom(), from);
                if (open.isPresent()) {
                    prices.truncate(open.get().id(), from, newId);
                    previous = open.get().id();
                }
            }
            String promoType = pl.type() == ListType.PROMO
                    ? ("MARKDOWN".equals(c.reasonCode()) || "CLEARANCE".equals(c.reasonCode()) ? c.reasonCode() : "TPR") : null;
            prices.insert(newId, pl.id(), l.sku(), l.uom(), l.amount(), from, l.effectiveTo(), l.tierMode(), l.tiers(),
                    l.promoEventId(), promoType, c.id(), l.lineNo(), UserContext.actorOrSystem());
            crs.setLinePrices(c.id(), l.lineNo(), previous, newId);
            if (from.isBefore(now.plus(24, ChronoUnit.HOURS))) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("sku", l.sku());
                payload.put("zone", pl.zone());
                payload.put("country", pl.country());
                payload.put("channel", pl.channel());
                payload.put("priceListCode", pl.code());
                payload.put("amount", Map.of("amount", plain(l.amount()), "currency", pl.currency()));
                payload.put("effectiveFrom", from.toString());
                payload.put("changeRequestId", c.id());
                payload.put("priceId", newId.toString());
                audit.emit(AuditService.PRICE_SCHEDULED, l.sku() + ":" + (pl.zone() == null ? pl.country() : pl.zone()), pl.zone(), payload);
            }
            if (!from.isAfter(now)) activateNow = true;
            cache.sku(l.sku(), l.uom());
        }
        if (rollbackMode) {
            CrRow orig = crs.find(c.rollbackOf()).orElseThrow();
            if (orig.status() == CrStatus.PUBLISHED) {
                crs.updateHeader(withRolledBackBy(orig, c.id()), CrStatus.ROLLED_BACK, orig.version());
                audit.record("ROLLBACK", "ChangeRequest", orig.id(), orig.id(), "PUBLISHED → ROLLED_BACK by " + c.id(), null, null);
            }
        }
        if (activateNow && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    activation.tick();
                }
            });
        }
    }

    // =====================================================================================================  helpers

    private List<LineRow> revalidateAll(CrRow c, CurrentUser u) {
        List<LineRow> rows = crs.lines(c.id());
        List<Draft> drafts = rows.stream().map(LineValidator::fromRow).toList();
        PolicyResolver pr = validator.policyResolver();
        List<LineRow> out = new ArrayList<>();
        CurrentUser creator = UserContext.user();
        for (Draft d : drafts) {
            LineRow r = validator.validate(c.id(), d, c.reasonCode(), creator, drafts, pr, c.rollbackOf() != null);
            crs.upsertLine(r);
            out.add(r);
        }
        return out;
    }

    private CrRow recompute(CrRow c) {
        List<LineRow> rows = crs.lines(c.id());
        BigDecimal sum = BigDecimal.ZERO, max = null;
        int n = 0, warn = 0, block = 0;
        for (LineRow r : rows) {
            if (r.changePct() != null) {
                sum = sum.add(r.changePct());
                n++;
                max = max == null || r.changePct().abs().compareTo(max) > 0 ? r.changePct().abs() : max;
            }
            if ("WARN".equals(r.worstResult())) warn++;
            if ("BLOCK".equals(r.worstResult())) block++;
        }
        BigDecimal avg = n == 0 ? null : sum.divide(BigDecimal.valueOf(n), 2, RoundingMode.HALF_UP);
        return new CrRow(c.id(), c.title(), c.description(), c.reasonCode(), c.status(), rows.size(), avg, max, warn, block,
                c.requiredApprovals(), c.approvalRound(), c.simulationId(), c.rollbackOf(), c.rolledBackBy(), c.createdBy(), c.createdAt(),
                c.submittedAt(), c.updatedAt(), c.version());
    }

    private static CrRow with(CrRow c, List<String> required) {
        return new CrRow(c.id(), c.title(), c.description(), c.reasonCode(), c.status(), c.lineCount(), c.avgChangePct(), c.maxAbsChangePct(),
                c.warnCount(), c.blockCount(), required, c.approvalRound(), c.simulationId(), c.rollbackOf(), c.rolledBackBy(), c.createdBy(),
                c.createdAt(), c.submittedAt(), c.updatedAt(), c.version());
    }

    private static CrRow withRound(CrRow c, int round) {
        return new CrRow(c.id(), c.title(), c.description(), c.reasonCode(), c.status(), c.lineCount(), c.avgChangePct(), c.maxAbsChangePct(),
                c.warnCount(), c.blockCount(), List.of(), round, c.simulationId(), c.rollbackOf(), c.rolledBackBy(), c.createdBy(),
                c.createdAt(), c.submittedAt(), c.updatedAt(), c.version());
    }

    private static CrRow withRolledBackBy(CrRow c, String by) {
        return new CrRow(c.id(), c.title(), c.description(), c.reasonCode(), c.status(), c.lineCount(), c.avgChangePct(), c.maxAbsChangePct(),
                c.warnCount(), c.blockCount(), c.requiredApprovals(), c.approvalRound(), c.simulationId(), c.rollbackOf(), by, c.createdBy(),
                c.createdAt(), c.submittedAt(), c.updatedAt(), c.version());
    }

    private CrRow editable(String id, String ifMatch, CurrentUser u) {
        CrRow c = crs.lock(id).orElseThrow(() -> ApiException.notFound("Change request " + id));
        checkVersion(c, ifMatch);
        if (!c.status().editable()) throw new DomainException("INVALID_STATE_TRANSITION", id + " is " + c.status() + "; only DRAFT requests can be edited (BR-14)");
        if (!c.createdBy().equals(u.username()) && !u.hasRole(CurrentUser.ADMIN)) throw ApiException.forbidden("Only the creator can edit " + id);
        return c;
    }

    /** E-06: If-Match carries the version as ETag ("3" or W/"3"). */
    public static void checkVersion(CrRow c, String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank() || "*".equals(ifMatch.trim())) return;
        String v = ifMatch.replace("W/", "").replace("\"", "").trim();
        if (!v.equals(String.valueOf(c.version())))
            throw new DomainException("VERSION_CONFLICT", c.id() + " is at version " + c.version() + " but If-Match was " + ifMatch + "; reload and retry");
    }

    private static void requireRole(CurrentUser u, String role) {
        if (!u.hasRole(role)) throw ApiException.forbidden("Requires role " + role);
    }

    /** SERIALIZABLE with up to 3 retries on 40001 (DB design §4). */
    private ChangeRequestDto retrying(Supplier<String> work) {
        ConcurrencyFailureException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String id = serializable.execute(s -> work.get());
                return get(id);
            } catch (ConcurrencyFailureException e) {
                last = e;
                try {
                    Thread.sleep(25L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        throw last;
    }

    private ChangeRequestDto toDto(CrRow c, List<LineRow> lines, List<ApprovalRow> approvals, List<ActivityDto> activity, int slaHours) {
        Instant now = clock.instant();
        List<String> approvedGroups = approvals.stream().filter(a -> a.round() == c.approvalRound() && "APPROVED".equals(a.decision()))
                .map(ApprovalRow::group).toList();
        List<String> pending = c.status() == CrStatus.SUBMITTED
                ? c.requiredApprovals().stream().filter(g -> !approvedGroups.contains(g)).toList() : List.of();
        Long waiting = c.status() == CrStatus.SUBMITTED && c.submittedAt() != null ? Duration.between(c.submittedAt(), now).toHours() : null;
        List<CrLineDto> lineDtos = lines == null ? null : lines.stream().map(this::lineDto).toList();
        Instant earliest = lines == null ? null : lines.stream().map(LineRow::effectiveFrom).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
        Map<String, Object> impact = null;
        if (lines != null && c.simulationId() != null) {
            impact = jobs.simulation(c.simulationId(), false).map(s -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("simulationId", s.id());
                m.put("status", s.status());
                m.put("summary", s.summary());
                return m;
            }).orElse(null);
        }
        int pass = lines == null ? Math.max(0, c.lineCount() - c.warnCount() - c.blockCount())
                : (int) lines.stream().filter(l -> "PASS".equals(l.worstResult())).count();
        return new ChangeRequestDto(c.id(), c.title(), c.description(), c.status().name(), c.reasonCode(), c.lineCount(), c.avgChangePct(),
                c.maxAbsChangePct(), c.warnCount(), c.blockCount(), pass, c.requiredApprovals(), pending,
                approvals.stream().map(a -> new ApprovalDto(a.group(), a.decidedBy(), a.decidedAt(), a.decision(), a.comment(), a.round())).toList(),
                c.createdBy(), c.createdAt(), c.submittedAt(), c.updatedAt(), c.version(), c.rollbackOf(), c.rolledBackBy(), c.simulationId(),
                earliest, waiting, waiting == null ? null : waiting >= slaHours, lineDtos, activity, impact);
    }

    private CrLineDto lineDto(LineRow l) {
        Optional<ItemInfo> item = l.sku() == null ? Optional.empty() : book.item(l.sku());
        Optional<PriceListInfo> pl = l.priceListCode() == null ? Optional.empty() : ref.priceList(l.priceListCode());
        String currency = pl.map(PriceListInfo::currency).orElse(null);
        BigDecimal mrp = item.isPresent() && pl.isPresent() ? item.get().mrp(pl.get().country()) : null;
        String autoTruncate = null;
        if (l.previousPriceId() != null && l.newPriceId() == null && l.effectiveFrom() != null)
            autoTruncate = "Current open-ended price will end at " + l.effectiveFrom() + " (FR-012)";
        List<CheckDto> checks = l.checks() == null ? List.of() : l.checks().stream()
                .map((CheckResult k) -> new CheckDto(k.check().name(), k.result().name(), k.code(), k.message())).toList();
        return new CrLineDto(l.lineNo(), l.priceListCode(), l.sku(), item.map(ItemInfo::name).orElse(null), l.uom(), plain(l.amount()), currency,
                l.effectiveFrom(), l.effectiveTo(), l.effectiveNow(), tiers(l), l.tierMode(), l.promoEventId(), plain(l.currentAmount()),
                l.changePct(), l.marginPct(), plain(mrp), l.worstResult(), checks,
                l.previousPriceId() == null ? null : l.previousPriceId().toString(), l.newPriceId() == null ? null : l.newPriceId().toString(),
                autoTruncate, l.restoreNone());
    }

    private static List<TierDto> tiers(LineRow l) {
        return l.tiers() == null ? null : l.tiers().stream()
                .map(t -> new TierDto(t.minQty().stripTrailingZeros().toPlainString(), plain(t.amount()),
                        t.pctOff() == null ? null : t.pctOff().stripTrailingZeros().toPlainString())).toList();
    }

    static String plain(BigDecimal v) {
        return v == null ? null : v.setScale(Math.max(2, Math.min(4, v.stripTrailingZeros().scale())), RoundingMode.HALF_UP).toPlainString();
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

    /** Used by the bulk upload worker (no If-Match: the job owns the CR while it runs). */
    public void addLinesFromJob(String crId, List<CrLineInput> inputs, CurrentUser u) {
        tx.executeWithoutResult(s -> UserContext.runAs(u, () -> {
            CrRow c = crs.lock(crId).orElseThrow();
            addLines(crId, "\"" + c.version() + "\"", inputs);
        }));
    }
}
