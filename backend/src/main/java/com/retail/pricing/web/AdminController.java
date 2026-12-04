package com.retail.pricing.web;

import com.retail.pricing.repo.AuditRepository;
import com.retail.pricing.service.AdminService;
import com.retail.pricing.service.ReportService;
import com.retail.pricing.web.dto.Dtos.ApprovalMatrixDto;
import com.retail.pricing.web.dto.Dtos.GuardrailPolicyDto;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Admin (guardrails, approval matrix, users, outbox) plus audit and report endpoints. */
@RestController
public class AdminController {

    private final AdminService admin;
    private final ReportService reports;

    public AdminController(AdminService admin, ReportService reports) {
        this.admin = admin;
        this.reports = reports;
    }

    @GetMapping("/v1/admin/guardrail-policies")
    public Map<String, List<GuardrailPolicyDto>> policies() {
        return Map.of("items", admin.listPolicies());
    }

    @PostMapping("/v1/admin/guardrail-policies")
    public ResponseEntity<GuardrailPolicyDto> createPolicy(@Valid @RequestBody GuardrailPolicyDto body) {
        GuardrailPolicyDto p = admin.createPolicy(body);
        return ResponseEntity.created(URI.create("/v1/admin/guardrail-policies/" + p.id())).body(p);
    }

    @GetMapping("/v1/admin/approval-matrix")
    public ApprovalMatrixDto matrix() {
        return admin.matrix();
    }

    @PutMapping("/v1/admin/approval-matrix")
    public ApprovalMatrixDto updateMatrix(@RequestBody ApprovalMatrixDto body) {
        return admin.updateMatrix(body);
    }

    @GetMapping("/v1/admin/users")
    public Map<String, Object> users() {
        return Map.of("items", admin.users());
    }

    @GetMapping("/v1/admin/outbox")
    public Map<String, Object> outbox(@RequestParam(required = false) String filter) {
        return admin.outbox(filter);
    }

    @PostMapping("/v1/admin/outbox/{id}:replay")
    public ResponseEntity<Void> replay(@PathVariable long id) {
        admin.replay(id);
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/v1/audit")
    public Map<String, List<AuditRepository.AuditRow>> audit(@RequestParam(required = false) String entityType,
                                                             @RequestParam(required = false) String entityId,
                                                             @RequestParam(required = false) String actor,
                                                             @RequestParam(required = false) String action,
                                                             @RequestParam(required = false) String crId,
                                                             @RequestParam(required = false) Integer days,
                                                             @RequestParam(defaultValue = "200") int limit) {
        return Map.of("items", admin.audit(entityType, entityId, actor, action, crId, days, limit));
    }

    @GetMapping("/v1/audit:verify")
    public Map<String, Object> verify() {
        return admin.verifyAudit();
    }

    @GetMapping("/v1/reports/dashboard")
    public Map<String, Object> dashboard() {
        return reports.dashboard();
    }

    @GetMapping("/v1/reports/omnibus-prior-price")
    public Map<String, Object> omnibus(@RequestParam String sku, @RequestParam String zone, @RequestParam String channel,
                                       @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reports.omnibus(sku, zone, channel, date);
    }

    @GetMapping(value = "/v1/reports/price-changes.csv", produces = "text/csv")
    public ResponseEntity<String> priceChangesCsv(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                  @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"price-changes-" + from + "-" + to + ".csv\"")
                .body(reports.priceChangesCsv(from, to));
    }
}
