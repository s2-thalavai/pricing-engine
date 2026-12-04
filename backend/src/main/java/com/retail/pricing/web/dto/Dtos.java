package com.retail.pricing.web.dto;

import com.retail.pricing.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** API contract types, aligned with pricing-api.openapi.yaml. Amounts travel as strings (no float loss). */
public final class Dtos {
    private Dtos() {}

    public record MoneyDto(String amount, String currency) {
        public static MoneyDto of(Money m) {
            return m == null ? null : new MoneyDto(m.display(), m.currency());
        }
    }

    // ------------------------------------------------------------------ resolution

    public record ResolveLineDto(String lineId, @NotBlank String sku, String uom, @NotBlank String qty) {}

    public record ResolveRequest(String storeId, String zone, @NotBlank String channel, String accountId, String asOf, Boolean explain,
                                 @NotEmpty @Valid List<ResolveLineDto> lines) {}

    public record ExplainDto(String source, MoneyDto amount, String outcome, String reason) {}

    public record ResolvedLineDto(String lineId, String status, String sku, String uom, String qty, MoneyDto unitPrice, MoneyDto extendedPrice,
                                  MoneyDto basePrice, Boolean taxInclusive, String priceSource, String priceRecordId, Integer priceRecordVersion,
                                  String contractId, String promoEventId, MoneyDto lowestPrior30d, List<String> warnings,
                                  List<ExplainDto> explain, List<String> trace) {}

    public record ResolveResponse(String traceId, String zone, String storeId, Instant asOf, String channel, String accountId,
                                  List<ResolvedLineDto> lines) {}

    // ------------------------------------------------------------------ change requests

    public record ChangeRequestCreate(@NotBlank @Size(max = 200) String title, @NotBlank String reasonCode, String description) {}

    public record TierDto(String minQty, String amount, String pctOff) {}

    public record CrLineInput(String priceListCode, String sku, String uom, String amount, String effectiveFrom, String effectiveTo,
                              List<TierDto> tiers, String tierMode, String promoEventId) {}

    public record AddLinesRequest(@NotNull @Size(min = 1, max = 1000) List<CrLineInput> lines) {}

    public record CheckDto(String check, String result, String code, String message) {}

    public record CrLineDto(int lineNo, String priceListCode, String sku, String itemName, String uom, String amount, String currency,
                            Instant effectiveFrom, Instant effectiveTo, boolean effectiveNow, List<TierDto> tiers, String tierMode,
                            String promoEventId, String currentAmount, BigDecimal changePct, BigDecimal marginPct, String mrp,
                            String worstResult, List<CheckDto> checks, String previousPriceId, String newPriceId, String autoTruncate,
                            boolean restoreNone) {}

    public record ApprovalDto(String group, String by, Instant at, String decision, String comment, int round) {}

    public record ActivityDto(Instant at, String actor, String action, String summary) {}

    public record ChangeRequestDto(String id, String title, String description, String status, String reasonCode, int lineCount,
                                   BigDecimal avgChangePct, BigDecimal maxAbsChangePct, int warnCount, int blockCount, int passCount,
                                   List<String> requiredApprovals, List<String> pendingApprovals, List<ApprovalDto> approvals,
                                   String createdBy, Instant createdAt, Instant submittedAt, Instant updatedAt, int version,
                                   String rollbackOf, String rolledBackBy, String simulationId, Instant earliestEffective,
                                   Long waitingHours, Boolean slaBreached, List<CrLineDto> lines, List<ActivityDto> activity,
                                   Map<String, Object> impact) {}

    public record CommentBody(@Size(max = 2000) String comment) {}

    public record ApplyEndingRequest(List<Integer> lineNos) {}

    // ------------------------------------------------------------------ contracts

    public record ContractLineDto(Integer lineNo, String sku, String itemName, String categoryPath, @NotBlank String method,
                                  @NotBlank String value, String floorAmount, String exampleSku, String exampleItem, String exampleList,
                                  String exampleContract, BigDecimal exampleMarginPct) {}

    public record ContractDto(String id, @NotBlank String accountId, String accountName, String number, @NotNull LocalDate validFrom,
                              @NotNull LocalDate validTo, @NotBlank String currency, Boolean exclusive, String status, Integer version,
                              String createdBy, String approvedBy, Long daysLeft, @NotEmpty @Valid List<ContractLineDto> lines) {}

    // ------------------------------------------------------------------ simulations

    public record ScenarioDto(String name, List<String> categoryPaths, List<String> zones, BigDecimal adjustmentPct, Boolean applyEnding) {}

    public record SimulationRequest(String changeRequestId, ScenarioDto scenario, String elasticityVersion) {}

    public record SimulationDto(String id, String name, String status, BigDecimal progressPct, Object summary, Object cells, Object inputs,
                                Object scenario, String changeRequestId, String createdBy, Instant createdAt, Instant completedAt, String error) {}

    // ------------------------------------------------------------------ admin

    public record GuardrailPolicyDto(Long id, @NotBlank String type, @NotBlank String scopeType, String scopeValue, Map<String, Object> params,
                                     String mode, Instant effectiveFrom, String createdBy) {}

    public record ApprovalMatrixDto(BigDecimal autoMaxPct, Integer autoMaxLines, BigDecimal pmMaxPct, Integer pmMaxLines, Integer slaHours) {}

    public record Page<T>(List<T> items, String nextPageToken) {}
}
