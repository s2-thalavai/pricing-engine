package com.retail.pricing.domain.model;

import com.retail.pricing.domain.Enums.ContractMethod;
import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.Enums.TierMode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-model records used by resolution, validation and simulation. */
public final class Model {
    private Model() {}

    public record ZoneInfo(String code, String name, String country, String currency) {}

    /** FR-005 item projection. MRP is per country (India Legal Metrology). */
    public record ItemInfo(String sku, String name, String baseUom, String categoryPath, boolean taxInclusive,
                           Map<String, BigDecimal> mrpByCountry, Map<String, BigDecimal> mapByCountry) {
        public BigDecimal mrp(String country) { return mrpByCountry == null ? null : mrpByCountry.get(country); }
        public BigDecimal map(String country) { return mapByCountry == null ? null : mapByCountry.get(country); }
    }

    /** FR-013: a tier has either a unit amount or a % off the base price. */
    public record Tier(BigDecimal minQty, BigDecimal amount, BigDecimal pctOff) {
        public BigDecimal unitAmount(BigDecimal base) {
            if (amount != null) return amount;
            return base.multiply(BigDecimal.ONE.subtract(pctOff.movePointLeft(2))).setScale(4, RoundingMode.HALF_UP);
        }
    }

    public record PriceListInfo(long id, String code, String name, ListType type, String currency, String channel,
                                String zone, String country, int priority, String status) {}

    /** A price record (FR-010) joined with its price list. effectiveTo is exclusive (BR-01). */
    public record PriceRecord(UUID id, int version, String priceListCode, ListType listType, String zone, String country,
                              String channel, String currency, int priority, String uom, BigDecimal amount,
                              Instant effectiveFrom, Instant effectiveTo, String status, TierMode tierMode, List<Tier> tiers,
                              String promoEventId, String promoType, String changeRequestId) {
        public boolean activeAt(Instant t) {
            return !t.isBefore(effectiveFrom) && (effectiveTo == null || t.isBefore(effectiveTo));
        }
        public boolean hasTiers() { return tiers != null && !tiers.isEmpty() && tierMode != null; }
    }

    /** One contract line with its header (FR-014). validTo is exclusive. */
    public record ContractLineView(String contractId, String accountId, boolean exclusive, String currency, String status,
                                   Instant validFrom, Instant validTo, int lineNo, String sku, String categoryPath,
                                   ContractMethod method, BigDecimal value, BigDecimal floorAmount) {
        public boolean validAt(Instant t) { return !t.isBefore(validFrom) && t.isBefore(validTo); }
        public boolean eligibleStatus() { return "ACTIVE".equals(status) || "APPROVED".equals(status) || "EXPIRED".equals(status); }
    }

    public static int categoryDepth(String path) {
        return path == null || path.isBlank() ? 0 : path.split("/").length;
    }

    /** True when itemPath equals prefix or lies below it ("HOME/HOME-CARE" matches "HOME/HOME-CARE/LAUNDRY"). */
    public static boolean categoryMatches(String itemPath, String prefix) {
        if (itemPath == null || prefix == null) return false;
        return itemPath.equals(prefix) || itemPath.startsWith(prefix + "/");
    }
}
