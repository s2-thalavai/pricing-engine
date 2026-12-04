package com.retail.pricing.domain.resolution;

import com.retail.pricing.domain.CurrencyUnits;
import com.retail.pricing.domain.Enums.LineStatus;
import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.Enums.Outcome;
import com.retail.pricing.domain.Enums.PriceSource;
import com.retail.pricing.domain.Enums.TierMode;
import com.retail.pricing.domain.Money;
import com.retail.pricing.domain.model.Model;
import com.retail.pricing.domain.model.Model.ContractLineView;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.Tier;
import com.retail.pricing.domain.model.Model.ZoneInfo;
import com.retail.pricing.domain.resolution.ResolutionTypes.Candidate;
import com.retail.pricing.domain.resolution.ResolutionTypes.PriceLineRequest;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolveContext;
import com.retail.pricing.domain.resolution.ResolutionTypes.ResolvedLine;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Price resolution algorithm, FRD §4. Implements BR-02 (exclusive contract, else best price), BR-03 (volume /
 * graduated tiers), BR-04 (contract methods + floor), BR-05 (scale-4 arithmetic, HALF_UP to minor unit),
 * BR-16 (PRICE_NOT_FOUND, never zero) and BR-17 (contract validity bounds the contract only).
 * Stateless and side-effect free: safe to call from any thread.
 */
public class PriceResolver {

    private static final Set<String> EU = Set.of("AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR",
            "HU", "IE", "IT", "LV", "LT", "LU", "MT", "NL", "PL", "PT", "RO", "SK", "SI", "ES", "SE");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final PriceBook book;

    public PriceResolver(PriceBook book) {
        this.book = book;
    }

    public List<ResolvedLine> resolve(ResolveContext ctx, List<PriceLineRequest> lines) {
        ZoneInfo zone = book.zone(ctx.zone()).orElseThrow(() ->
                new com.retail.pricing.domain.DomainException("ZONE_UNKNOWN", "Unknown zone " + ctx.zone()));
        List<String> ctxWarnings = new ArrayList<>();
        boolean accountKnown = ctx.accountId() == null || book.accountExists(ctx.accountId());
        if (!accountKnown) ctxWarnings.add("ACCOUNT_UNKNOWN"); // UC-09 A1
        List<ResolvedLine> out = new ArrayList<>(lines.size());
        for (PriceLineRequest line : lines) {
            out.add(resolveLine(ctx, zone, accountKnown ? ctx.accountId() : null, line, ctxWarnings));
        }
        return out;
    }

    private ResolvedLine resolveLine(ResolveContext ctx, ZoneInfo zone, String accountId, PriceLineRequest line, List<String> ctxWarnings) {
        List<String> trace = new ArrayList<>();
        List<String> warnings = new ArrayList<>(ctxWarnings);
        Optional<ItemInfo> itemOpt = book.item(line.sku());
        if (itemOpt.isEmpty()) {
            trace.add("item " + line.sku() + " not in item projection");
            return ResolvedLine.notFound(line.lineId(), line.sku(), LineStatus.SKU_UNKNOWN, warnings, trace);
        }
        ItemInfo item = itemOpt.get();
        String uom = line.uom() == null || line.uom().isBlank() ? item.baseUom() : line.uom();
        BigDecimal qty = line.qty();
        String currency = zone.currency();
        String channel = ctx.channel().name();

        List<PriceRecord> all = book.prices(item.sku(), uom).stream()
                .filter(p -> p.activeAt(ctx.asOf()))
                .filter(p -> currency.equals(p.currency()))
                .filter(p -> zoneScore(p, zone) > 0 && channelScore(p, channel) > 0)
                .toList();

        // ---- base list price: zone -> national fallback, channel -> ALL fallback, then priority (1 = highest)
        PriceRecord base = all.stream().filter(p -> p.listType() == ListType.LIST)
                .max(Comparator.<PriceRecord>comparingInt(p -> zoneScore(p, zone))
                        .thenComparingInt(p -> channelScore(p, channel))
                        .thenComparing(p -> -p.priority()))
                .orElse(null);

        List<Candidate> cands = new ArrayList<>();
        List<PriceRecord> candRecords = new ArrayList<>();
        BigDecimal graduatedExt = null;

        if (base != null) {
            cands.add(new Candidate(PriceSource.LIST, scale4(base.amount()), null, base.priceListCode()));
            candRecords.add(base);
            trace.add("base price " + base.id() + " v" + base.version() + ", " + base.priceListCode()
                    + (base.changeRequestId() != null ? ", " + base.changeRequestId() : ""));
            if (base.hasTiers()) {
                List<Tier> tiers = base.tiers().stream().sorted(Comparator.comparing(Tier::minQty)).toList();
                Tier applicable = null;
                for (Tier t : tiers) if (t.minQty().compareTo(qty) <= 0) applicable = t;
                if (applicable != null && applicable.minQty().compareTo(BigDecimal.ONE) > 0) {
                    if (base.tierMode() == TierMode.VOLUME) {
                        cands.add(new Candidate(PriceSource.TIER, scale4(applicable.unitAmount(base.amount())), null,
                                "VOLUME tier minQty=" + strip(applicable.minQty())));
                        candRecords.add(base);
                    } else {
                        graduatedExt = graduatedExtended(tiers, base.amount(), qty, currency);
                        BigDecimal effUnit = graduatedExt.divide(qty, 4, RoundingMode.HALF_UP);
                        cands.add(new Candidate(PriceSource.TIER, effUnit, null,
                                "GRADUATED bands, extended " + graduatedExt.toPlainString()));
                        candRecords.add(base);
                        trace.add("graduated: " + graduatedTrace(tiers, base.amount(), qty, currency) + " = " + graduatedExt.toPlainString());
                    }
                }
            }
        } else {
            trace.add("no list price for " + item.sku() + "/" + uom + " in " + zone.code() + "/" + channel);
        }

        // ---- promotions (TPR / MARKDOWN / CLEARANCE)
        all.stream().filter(p -> p.listType() == ListType.PROMO)
                .sorted(Comparator.comparingInt(PriceRecord::priority))
                .forEach(p -> {
                    cands.add(new Candidate(PriceSource.PROMO, scale4(p.amount()), null,
                            p.priceListCode() + (p.promoType() != null ? " " + p.promoType() : "")
                                    + (p.promoEventId() != null ? " " + p.promoEventId() : "")));
                    candRecords.add(p);
                });

        // ---- contract (BR-04, BR-17)
        ContractLineView contract = null;
        if (accountId != null) {
            contract = bestContractLine(accountId, item, currency, ctx);
            if (contract != null) {
                trace.add("contract " + contract.contractId() + " (" + contract.status() + ", "
                        + (contract.exclusive() ? "exclusive" : "non-exclusive") + ")");
                BigDecimal amt = null;
                String calc;
                String target = contract.sku() != null ? "SKU " + contract.sku() : "category " + contract.categoryPath();
                switch (contract.method()) {
                    case FIXED -> {
                        amt = contract.value();
                        calc = "FIXED " + contract.value().toPlainString();
                    }
                    case DISCOUNT_OFF_LIST -> {
                        if (base != null) {
                            amt = base.amount().multiply(BigDecimal.ONE.subtract(contract.value().divide(HUNDRED, 8, RoundingMode.HALF_UP)));
                            calc = strip(contract.value()) + "% off list";
                            trace.add(base.amount().setScale(2, RoundingMode.HALF_UP).toPlainString() + " × (1 − "
                                    + contract.value().divide(HUNDRED, 4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                                    + ") = " + scale4(amt).toPlainString());
                        } else calc = "discount off list but no list price";
                    }
                    case COST_PLUS -> {
                        Optional<BigDecimal> cost = book.cost(item.sku(), ctx.asOf());
                        if (cost.isPresent()) {
                            amt = cost.get().multiply(BigDecimal.ONE.add(contract.value().divide(HUNDRED, 8, RoundingMode.HALF_UP)));
                            calc = "cost " + cost.get().setScale(2, RoundingMode.HALF_UP).toPlainString() + " + " + strip(contract.value()) + "%";
                        } else calc = "cost plus but no cost on file";
                    }
                    default -> calc = "?";
                }
                String reason = contract.contractId() + " " + target + " " + calc
                        + (contract.floorAmount() != null ? ", floor " + contract.floorAmount().setScale(2, RoundingMode.HALF_UP).toPlainString() : "");
                if (amt == null) {
                    cands.add(new Candidate(PriceSource.CONTRACT, null, Outcome.NOT_ELIGIBLE, reason));
                    candRecords.add(null);
                    contract = null;
                } else {
                    if (contract.floorAmount() != null && amt.compareTo(contract.floorAmount()) < 0) {
                        trace.add("floor applied: " + scale4(amt).toPlainString() + " → " + contract.floorAmount().toPlainString());
                        amt = contract.floorAmount();
                    }
                    cands.add(new Candidate(PriceSource.CONTRACT, scale4(amt), null, reason));
                    candRecords.add(null);
                }
            } else {
                trace.add("no contract line for account " + accountId + " at " + ctx.asOf());
            }
        }

        List<Integer> eligible = new ArrayList<>();
        for (int i = 0; i < cands.size(); i++) if (cands.get(i).outcome() != Outcome.NOT_ELIGIBLE) eligible.add(i);
        if (eligible.isEmpty()) {
            return ResolvedLine.notFound(line.lineId(), item.sku(), LineStatus.PRICE_NOT_FOUND, warnings, trace);
        }

        int winnerIdx;
        boolean exclusiveWin = false;
        if (contract != null && contract.exclusive()) {
            // BR-02 (1): an exclusive active contract line wins regardless of lower prices
            winnerIdx = indexOfSource(cands, PriceSource.CONTRACT);
            exclusiveWin = true;
            trace.add("exclusive contract overrides all other candidates");
        } else {
            winnerIdx = eligible.stream().min(Comparator.<Integer, BigDecimal>comparing(i -> cands.get(i).amount())
                    .thenComparing(i -> -cands.get(i).source().rank)).orElseThrow();
            StringBuilder sb = new StringBuilder("select min(");
            for (int k = 0; k < eligible.size(); k++) {
                Candidate c = cands.get(eligible.get(k));
                if (k > 0) sb.append(", ");
                sb.append(c.source()).append(' ').append(c.amount().setScale(2, RoundingMode.HALF_UP).toPlainString());
            }
            trace.add(sb.append(')').toString());
        }

        List<Candidate> explained = new ArrayList<>();
        for (int i = 0; i < cands.size(); i++) {
            Candidate c = cands.get(i);
            Outcome o = c.outcome() == Outcome.NOT_ELIGIBLE ? Outcome.NOT_ELIGIBLE
                    : i == winnerIdx ? Outcome.WON
                    : exclusiveWin ? Outcome.EXCLUSIVE_OVERRIDE : Outcome.LOST_HIGHER;
            explained.add(c.withOutcome(o));
        }
        Candidate winner = cands.get(winnerIdx);
        PriceRecord winnerRecord = candRecords.get(winnerIdx);

        // ---- finalize (BR-05, India MRP defensive cap)
        int minor = CurrencyUnits.minorUnits(currency);
        BigDecimal unit = winner.amount().setScale(minor, RoundingMode.HALF_UP);
        trace.add("round HALF_UP, " + minor + " dp → " + unit.toPlainString());
        BigDecimal mrp = item.mrp(zone.country());
        boolean capped = false;
        if ("IN".equals(zone.country()) && mrp != null && unit.compareTo(mrp) > 0) {
            unit = mrp.setScale(minor, RoundingMode.HALF_UP);
            capped = true;
            warnings.add("MRP_CAPPED");
            trace.add("capped at MRP " + unit.toPlainString());
        }
        BigDecimal ext = (winner.source() == PriceSource.TIER && graduatedExt != null && !capped)
                ? graduatedExt
                : unit.multiply(qty).setScale(minor, RoundingMode.HALF_UP);

        Money lowestPrior = null;
        if (EU.contains(zone.country()) && winner.source() == PriceSource.PROMO && winnerRecord != null) {
            lowestPrior = book.lowestPrior30d(item.sku(), zone.code(), channel, winnerRecord.effectiveFrom())
                    .map(a -> Money.of(a, currency).rounded()).orElse(null);
        }

        PriceRecord recordForId = winnerRecord != null ? winnerRecord : base;
        return new ResolvedLine(line.lineId(), LineStatus.OK, item.sku(), uom, qty,
                Money.of(unit, currency), Money.of(ext, currency),
                base != null ? Money.of(base.amount(), currency).rounded() : null,
                item.taxInclusive(), winner.source(),
                recordForId != null ? recordForId.id() : null,
                recordForId != null ? recordForId.version() : null,
                winner.source() == PriceSource.CONTRACT && contract != null ? contract.contractId() : null,
                winner.source() == PriceSource.PROMO && winnerRecord != null ? winnerRecord.promoEventId() : null,
                lowestPrior, warnings, ctx.explain() ? explained : null, ctx.explain() ? trace : null);
    }

    /** SKU line beats category line; among category lines the deepest path wins (FR-015). */
    private ContractLineView bestContractLine(String accountId, ItemInfo item, String currency, ResolveContext ctx) {
        return book.contractLines(accountId).stream()
                .filter(ContractLineView::eligibleStatus)
                .filter(cl -> cl.validAt(ctx.asOf()))                 // BR-17
                .filter(cl -> currency.equals(cl.currency()))
                .filter(cl -> item.sku().equals(cl.sku()) || (cl.sku() == null && Model.categoryMatches(item.categoryPath(), cl.categoryPath())))
                .max(Comparator.<ContractLineView>comparingInt(cl -> cl.sku() != null ? 1 : 0)
                        .thenComparingInt(cl -> Model.categoryDepth(cl.categoryPath()))
                        .thenComparingInt(cl -> cl.exclusive() ? 1 : 0))
                .orElse(null);
    }

    /** Σ band(qty_i × unit_i) with each band unit rounded to the minor unit (AC-03). */
    static BigDecimal graduatedExtended(List<Tier> tiers, BigDecimal base, BigDecimal qty, String currency) {
        int minor = CurrencyUnits.minorUnits(currency);
        BigDecimal total = BigDecimal.ZERO;
        for (int i = 0; i < tiers.size(); i++) {
            BigDecimal units = bandUnits(tiers, i, qty);
            if (units.signum() <= 0) continue;
            BigDecimal unit = tiers.get(i).unitAmount(base).setScale(minor, RoundingMode.HALF_UP);
            total = total.add(units.multiply(unit));
        }
        return total.setScale(minor, RoundingMode.HALF_UP);
    }

    private static BigDecimal bandUnits(List<Tier> tiers, int i, BigDecimal qty) {
        BigDecimal lowerExcl = tiers.get(i).minQty().subtract(BigDecimal.ONE);
        BigDecimal upper = i + 1 < tiers.size() ? tiers.get(i + 1).minQty().subtract(BigDecimal.ONE).min(qty) : qty;
        return upper.subtract(lowerExcl).max(BigDecimal.ZERO);
    }

    private static String graduatedTrace(List<Tier> tiers, BigDecimal base, BigDecimal qty, String currency) {
        int minor = CurrencyUnits.minorUnits(currency);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tiers.size(); i++) {
            BigDecimal units = bandUnits(tiers, i, qty);
            if (units.signum() <= 0) continue;
            if (!sb.isEmpty()) sb.append(" + ");
            sb.append(strip(units)).append('×').append(tiers.get(i).unitAmount(base).setScale(minor, RoundingMode.HALF_UP).toPlainString());
        }
        return sb.toString();
    }

    private static int zoneScore(PriceRecord p, ZoneInfo zone) {
        if (p.zone() != null) return p.zone().equals(zone.code()) ? 2 : 0;
        return zone.country().equals(p.country()) ? 1 : 0;
    }

    private static int channelScore(PriceRecord p, String channel) {
        if (channel.equals(p.channel())) return 2;
        return "ALL".equals(p.channel()) ? 1 : 0;
    }

    private static int indexOfSource(List<Candidate> cands, PriceSource s) {
        for (int i = 0; i < cands.size(); i++) if (cands.get(i).source() == s) return i;
        throw new IllegalStateException("no candidate " + s);
    }

    private static BigDecimal scale4(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }

    private static String strip(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }
}
