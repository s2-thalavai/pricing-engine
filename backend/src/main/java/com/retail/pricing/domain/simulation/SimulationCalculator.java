package com.retail.pricing.domain.simulation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * FR-041 impact maths for one SKU × zone cell. Demand uses a constant-elasticity model:
 * units' = units × (newPrice / oldPrice)^elasticity, with trailing 13-week units as the base.
 */
public final class SimulationCalculator {
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private SimulationCalculator() {}

    public record CellInput(String sku, String name, String zone, String categoryPath, BigDecimal currentPrice, BigDecimal newPrice,
                            BigDecimal cost, BigDecimal units13w, double elasticity, BigDecimal competitorMedian) {}

    public record CellResult(String sku, String name, String zone, BigDecimal currentPrice, BigDecimal newPrice, BigDecimal changePct,
                             BigDecimal unitMargin, BigDecimal marginPct, BigDecimal competitorIndex,
                             BigDecimal unitsOld, BigDecimal unitsNew, BigDecimal revenueOld, BigDecimal revenueNew,
                             BigDecimal gmOld, BigDecimal gmNew, List<String> violations) {}

    public record Summary(int cells, BigDecimal revenueOld, BigDecimal revenueNew, BigDecimal revenueDeltaPct,
                          BigDecimal unitsDeltaPct, BigDecimal grossMarginDeltaPp, BigDecimal gmPctOld, BigDecimal gmPctNew,
                          BigDecimal indexOld, BigDecimal indexNew, Map<String, Integer> guardrailViolations) {}

    public static CellResult cell(CellInput in, List<String> violations) {
        BigDecimal ratio = in.newPrice().divide(in.currentPrice(), 10, RoundingMode.HALF_UP);
        BigDecimal unitsNew = BigDecimal.valueOf(in.units13w().doubleValue() * Math.pow(ratio.doubleValue(), in.elasticity()))
                .setScale(3, RoundingMode.HALF_UP);
        BigDecimal cost = in.cost() == null ? BigDecimal.ZERO : in.cost();
        BigDecimal revOld = in.currentPrice().multiply(in.units13w());
        BigDecimal revNew = in.newPrice().multiply(unitsNew);
        BigDecimal gmOld = in.currentPrice().subtract(cost).multiply(in.units13w());
        BigDecimal gmNew = in.newPrice().subtract(cost).multiply(unitsNew);
        BigDecimal change = in.newPrice().subtract(in.currentPrice()).multiply(HUNDRED).divide(in.currentPrice(), 2, RoundingMode.HALF_UP);
        BigDecimal unitMargin = in.newPrice().subtract(cost);
        BigDecimal marginPct = unitMargin.multiply(HUNDRED).divide(in.newPrice(), 2, RoundingMode.HALF_UP);
        BigDecimal idx = in.competitorMedian() == null ? null
                : in.newPrice().multiply(HUNDRED).divide(in.competitorMedian(), 1, RoundingMode.HALF_UP);
        return new CellResult(in.sku(), in.name(), in.zone(), in.currentPrice(), in.newPrice(), change, unitMargin.setScale(2, RoundingMode.HALF_UP),
                marginPct, idx, in.units13w(), unitsNew, revOld.setScale(2, RoundingMode.HALF_UP), revNew.setScale(2, RoundingMode.HALF_UP),
                gmOld.setScale(2, RoundingMode.HALF_UP), gmNew.setScale(2, RoundingMode.HALF_UP), violations);
    }

    public static Summary summarize(List<CellResult> cells, List<CellInput> inputs) {
        BigDecimal revOld = BigDecimal.ZERO, revNew = BigDecimal.ZERO, uOld = BigDecimal.ZERO, uNew = BigDecimal.ZERO,
                gmOld = BigDecimal.ZERO, gmNew = BigDecimal.ZERO, idxOldW = BigDecimal.ZERO, idxNewW = BigDecimal.ZERO, idxW = BigDecimal.ZERO;
        Map<String, Integer> viol = new TreeMap<>();
        for (int i = 0; i < cells.size(); i++) {
            CellResult c = cells.get(i);
            revOld = revOld.add(c.revenueOld());
            revNew = revNew.add(c.revenueNew());
            uOld = uOld.add(c.unitsOld());
            uNew = uNew.add(c.unitsNew());
            gmOld = gmOld.add(c.gmOld());
            gmNew = gmNew.add(c.gmNew());
            BigDecimal comp = inputs.get(i).competitorMedian();
            if (comp != null && comp.signum() > 0) {
                idxOldW = idxOldW.add(c.currentPrice().multiply(HUNDRED).divide(comp, 6, RoundingMode.HALF_UP).multiply(c.revenueOld()));
                idxNewW = idxNewW.add(c.newPrice().multiply(HUNDRED).divide(comp, 6, RoundingMode.HALF_UP).multiply(c.revenueOld()));
                idxW = idxW.add(c.revenueOld());
            }
            for (String v : c.violations()) viol.merge(v, 1, Integer::sum);
        }
        BigDecimal gmPctOld = pct(gmOld, revOld, 2);
        BigDecimal gmPctNew = pct(gmNew, revNew, 2);
        return new Summary(cells.size(), revOld.setScale(2, RoundingMode.HALF_UP), revNew.setScale(2, RoundingMode.HALF_UP),
                deltaPct(revNew, revOld), deltaPct(uNew, uOld),
                gmPctNew.subtract(gmPctOld), gmPctOld, gmPctNew,
                idxW.signum() == 0 ? null : idxOldW.divide(idxW, 1, RoundingMode.HALF_UP),
                idxW.signum() == 0 ? null : idxNewW.divide(idxW, 1, RoundingMode.HALF_UP), viol);
    }

    private static BigDecimal pct(BigDecimal num, BigDecimal den, int scale) {
        return den.signum() == 0 ? BigDecimal.ZERO : num.multiply(HUNDRED).divide(den, scale, RoundingMode.HALF_UP);
    }

    private static BigDecimal deltaPct(BigDecimal now, BigDecimal before) {
        return before.signum() == 0 ? BigDecimal.ZERO : now.subtract(before).multiply(HUNDRED).divide(before, 2, RoundingMode.HALF_UP);
    }
}
