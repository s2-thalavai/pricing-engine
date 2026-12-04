package com.retail.pricing.service;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.DomainException;
import com.retail.pricing.domain.Enums.ContractMethod;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.resolution.PriceBook;
import com.retail.pricing.repo.ContractRepository;
import com.retail.pricing.repo.ContractRepository.ContractRow;
import com.retail.pricing.repo.ContractRepository.LineRow;
import com.retail.pricing.repo.ReferenceRepository;
import com.retail.pricing.security.CurrentUser;
import com.retail.pricing.security.UserContext;
import com.retail.pricing.web.ApiException;
import com.retail.pricing.web.dto.Dtos.ContractDto;
import com.retail.pricing.web.dto.Dtos.ContractLineDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** B2B contracts (FR-014, FR-015, FRD §8.3). */
@Service
public class ContractService {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final ContractRepository contracts;
    private final ReferenceRepository ref;
    private final PriceBook book;
    private final AuditService audit;
    private final CacheEvictor cache;
    private final Clock clock;
    private final PricingProperties props;

    public ContractService(ContractRepository contracts, ReferenceRepository ref, PriceBook book, AuditService audit, CacheEvictor cache,
                           Clock clock, PricingProperties props) {
        this.contracts = contracts;
        this.ref = ref;
        this.book = book;
        this.audit = audit;
        this.cache = cache;
        this.clock = clock;
        this.props = props;
    }

    private LocalDate today() {
        return clock.instant().atZone(props.zone()).toLocalDate();
    }

    public List<ContractDto> list(String accountId, Integer expiringWithinDays) {
        return contracts.list(accountId, expiringWithinDays, today()).stream().map(c -> toDto(c, null)).toList();
    }

    public ContractDto get(String id) {
        ContractRow c = contracts.get(id).orElseThrow(() -> ApiException.notFound("Contract " + id));
        return toDto(c, contracts.lines(id));
    }

    @Transactional
    public ContractDto create(ContractDto in) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.CONTRACT_MANAGER, CurrentUser.ADMIN)) throw ApiException.forbidden("Requires pricing.contract.manager");
        if (!ref.accountExists(in.accountId())) throw ApiException.unprocessable("ACCOUNT_UNKNOWN", "Account " + in.accountId() + " does not exist");
        if (in.validTo().isBefore(in.validFrom())) throw ApiException.unprocessable("PERIOD_INVALID", "validTo must be on or after validFrom");
        String id = in.number() != null && !in.number().isBlank() ? in.number().trim() : contracts.nextId(in.validFrom().getYear());
        if (contracts.get(id).isPresent()) throw ApiException.conflict("DUPLICATE", "Contract " + id + " already exists");
        List<LineRow> lines = parseLines(in.lines(), 0);
        contracts.insert(new ContractRow(id, in.accountId(), null, in.validFrom(), in.validTo(), in.currency(), Boolean.TRUE.equals(in.exclusive()),
                "DRAFT", 0, u.username(), null), lines);
        audit.record("CREATE", "Contract", id, null, "Contract " + id + " created for " + in.accountId() + " (" + lines.size() + " line(s))", null,
                Map.of("accountId", in.accountId(), "exclusive", Boolean.TRUE.equals(in.exclusive())));
        return get(id);
    }

    @Transactional
    public ContractDto addLines(String id, List<ContractLineDto> in) {
        CurrentUser u = UserContext.user();
        if (!u.hasAnyRole(CurrentUser.CONTRACT_MANAGER, CurrentUser.ADMIN)) throw ApiException.forbidden("Requires pricing.contract.manager");
        ContractRow c = contracts.get(id).orElseThrow(() -> ApiException.notFound("Contract " + id));
        if (!"DRAFT".equals(c.status())) throw new DomainException("INVALID_STATE_TRANSITION", "Lines can only be added to DRAFT contracts; create a new version");
        List<LineRow> lines = parseLines(in, contracts.maxLineNo(id));
        contracts.insertLines(id, lines);
        audit.record("ADD_LINES", "Contract", id, null, lines.size() + " line(s) added", null, null);
        return get(id);
    }

    /** DRAFT → SUBMITTED → APPROVED/ACTIVE; SUSPENDED ⇄ ACTIVE (manual). Maker-checker applies to approval. */
    @Transactional
    public ContractDto transition(String id, String action, Integer expectedVersion) {
        CurrentUser u = UserContext.user();
        ContractRow c = contracts.get(id).orElseThrow(() -> ApiException.notFound("Contract " + id));
        int version = expectedVersion == null ? c.version() : expectedVersion;
        String from = c.status();
        String to;
        String approvedBy = null;
        switch (action) {
            case "submit" -> {
                require(from, "DRAFT");
                if (!u.hasAnyRole(CurrentUser.CONTRACT_MANAGER, CurrentUser.ADMIN)) throw ApiException.forbidden("Requires pricing.contract.manager");
                to = "SUBMITTED";
            }
            case "approve" -> {
                require(from, "SUBMITTED");
                if (!u.hasRole(CurrentUser.APPROVER)) throw ApiException.forbidden("Requires pricing.approver");
                if (u.username().equals(c.createdBy())) throw new DomainException("SOD_VIOLATION", "You created " + id + " and cannot approve it (BR-13)");
                LocalDate t = today();
                to = !c.validFrom().isAfter(t) && !c.validTo().isBefore(t) ? "ACTIVE" : c.validTo().isBefore(t) ? "EXPIRED" : "APPROVED";
                approvedBy = u.username();
            }
            case "suspend" -> {
                require(from, "ACTIVE");
                if (!u.hasAnyRole(CurrentUser.CONTRACT_MANAGER, CurrentUser.APPROVER, CurrentUser.ADMIN)) throw ApiException.forbidden("Not allowed");
                to = "SUSPENDED";
            }
            case "resume" -> {
                require(from, "SUSPENDED");
                if (!u.hasAnyRole(CurrentUser.CONTRACT_MANAGER, CurrentUser.APPROVER, CurrentUser.ADMIN)) throw ApiException.forbidden("Not allowed");
                to = c.validTo().isBefore(today()) ? "EXPIRED" : "ACTIVE";
            }
            default -> throw ApiException.notFound("Action " + action);
        }
        if (contracts.updateStatus(id, to, approvedBy, version) == 0)
            throw new DomainException("VERSION_CONFLICT", "Contract " + id + " was modified; reload and retry");
        audit.record(action.toUpperCase(), "Contract", id, null, from + " → " + to, Map.of("status", from), Map.of("status", to));
        audit.emit(AuditService.CONTRACT_CHANGED, c.accountId(), null, Map.of("contractId", id, "accountId", c.accountId(), "status", to));
        cache.account(c.accountId());
        return get(id);
    }

    private static void require(String from, String expected) {
        if (!expected.equals(from)) throw new DomainException("INVALID_STATE_TRANSITION", "Contract is " + from + ", expected " + expected);
    }

    private List<LineRow> parseLines(List<ContractLineDto> in, int start) {
        List<LineRow> out = new ArrayList<>();
        int n = start;
        for (ContractLineDto l : in) {
            boolean hasSku = l.sku() != null && !l.sku().isBlank();
            boolean hasCat = l.categoryPath() != null && !l.categoryPath().isBlank();
            if (hasSku == hasCat) throw ApiException.unprocessable("LINE_TARGET", "Each line targets a SKU or a category, not both (FR-014)");
            if (hasSku && ref.item(l.sku()).isEmpty()) throw ApiException.unprocessable("SKU_UNKNOWN", "SKU " + l.sku() + " is unknown");
            ContractMethod m;
            try {
                m = ContractMethod.valueOf(l.method());
            } catch (Exception e) {
                throw ApiException.unprocessable("METHOD_INVALID", "method must be FIXED, DISCOUNT_OFF_LIST or COST_PLUS");
            }
            BigDecimal value = new BigDecimal(l.value());
            if (value.signum() < 0 || (m == ContractMethod.DISCOUNT_OFF_LIST && value.compareTo(HUNDRED) >= 0))
                throw ApiException.unprocessable("VALUE_INVALID", "value out of range for " + m);
            BigDecimal floor = l.floorAmount() == null || l.floorAmount().isBlank() ? null : new BigDecimal(l.floorAmount());
            out.add(new LineRow(++n, hasSku ? l.sku().trim() : null, null, hasCat ? l.categoryPath().trim() : null, m, value, floor));
        }
        return out;
    }

    private ContractDto toDto(ContractRow c, List<LineRow> lines) {
        Long daysLeft = ChronoUnit.DAYS.between(today(), c.validTo());
        List<ContractLineDto> lineDtos = lines == null ? null : lines.stream().map(l -> lineDto(c, l)).toList();
        return new ContractDto(c.id(), c.accountId(), c.accountName(), c.id(), c.validFrom(), c.validTo(), c.currency(), c.exclusive(),
                c.status(), c.version(), c.createdBy(), c.approvedBy(), daysLeft, lineDtos);
    }

    /** Quote preview: list → contract for the SKU, or for the first priced item in the category, with margin. */
    private ContractLineDto lineDto(ContractRow c, LineRow l) {
        Instant now = clock.instant();
        Optional<ItemInfo> example = l.sku() != null ? book.item(l.sku())
                : ref.itemsInCategories(List.of(l.categoryPath())).stream().filter(i -> b2bList(i, c.currency(), now).isPresent()).findFirst();
        String exSku = null, exItem = null, exList = null, exContract = null;
        BigDecimal margin = null;
        if (example.isPresent()) {
            ItemInfo it = example.get();
            exSku = it.sku();
            exItem = it.name();
            Optional<BigDecimal> list = b2bList(it, c.currency(), now);
            BigDecimal cost = ref.cost(it.sku(), now).orElse(null);
            BigDecimal amt = switch (l.method()) {
                case FIXED -> l.value();
                case DISCOUNT_OFF_LIST -> list.map(b -> b.multiply(BigDecimal.ONE.subtract(l.value().divide(HUNDRED, 8, RoundingMode.HALF_UP)))).orElse(null);
                case COST_PLUS -> cost == null ? null : cost.multiply(BigDecimal.ONE.add(l.value().divide(HUNDRED, 8, RoundingMode.HALF_UP)));
            };
            if (amt != null && l.floorAmount() != null && amt.compareTo(l.floorAmount()) < 0) amt = l.floorAmount();
            if (amt != null) {
                amt = amt.setScale(2, RoundingMode.HALF_UP);
                exContract = amt.toPlainString();
                if (cost != null) margin = amt.subtract(cost).multiply(HUNDRED).divide(amt, 1, RoundingMode.HALF_UP);
            }
            exList = list.map(b -> b.setScale(2, RoundingMode.HALF_UP).toPlainString()).orElse(null);
        }
        return new ContractLineDto(l.lineNo(), l.sku(), l.itemName(), l.categoryPath(), l.method().name(),
                l.value().stripTrailingZeros().toPlainString(), l.floorAmount() == null ? null : l.floorAmount().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                exSku, exItem, exList, exContract, margin);
    }

    /** National or zonal B2B list price in the contract currency that is live now. */
    private Optional<BigDecimal> b2bList(ItemInfo it, String currency, Instant now) {
        return book.prices(it.sku(), it.baseUom()).stream()
                .filter(p -> p.listType() == com.retail.pricing.domain.Enums.ListType.LIST && p.activeAt(now) && currency.equals(p.currency()))
                .filter(p -> "B2B".equals(p.channel()) || "ALL".equals(p.channel()))
                .max(Comparator.comparingInt((PriceRecord p) -> "B2B".equals(p.channel()) ? 1 : 0).thenComparing(p -> -p.priority()))
                .map(PriceRecord::amount);
    }
}
