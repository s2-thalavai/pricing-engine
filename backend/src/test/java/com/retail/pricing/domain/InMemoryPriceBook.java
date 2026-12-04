package com.retail.pricing.domain;

import com.retail.pricing.domain.Enums.ContractMethod;
import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.Enums.TierMode;
import com.retail.pricing.domain.model.Model.ContractLineView;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.Tier;
import com.retail.pricing.domain.model.Model.ZoneInfo;
import com.retail.pricing.domain.resolution.PriceBook;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Fluent in-memory {@link PriceBook} for unit tests (no Spring, no DB). */
public class InMemoryPriceBook implements PriceBook {

    public static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private final Map<String, ZoneInfo> zones = new HashMap<>();
    private final Map<String, ItemInfo> items = new HashMap<>();
    private final List<PriceRecord> prices = new ArrayList<>();
    private final List<ContractLineView> contracts = new ArrayList<>();
    private final Map<String, BigDecimal> costs = new HashMap<>();
    private BigDecimal lowestPrior;

    public InMemoryPriceBook() {
        zones.put("IN-SOUTH-Z1", new ZoneInfo("IN-SOUTH-Z1", "South 1", "IN", "INR"));
        zones.put("DE-Z1", new ZoneInfo("DE-Z1", "Germany", "DE", "EUR"));
    }

    public InMemoryPriceBook item(String sku, String category, String mrp) {
        items.put(sku, new ItemInfo(sku, sku, "EA", category, true, mrp == null ? Map.of() : Map.of("IN", new BigDecimal(mrp)), Map.of()));
        return this;
    }

    public InMemoryPriceBook list(String sku, String zone, String channel, String amount) {
        return add(sku, ListType.LIST, "LIST-" + channel, zone, channel, amount, null, null, T0, null);
    }

    public InMemoryPriceBook nationalList(String sku, String channel, String amount) {
        return add(sku, ListType.LIST, "NAT-" + channel, null, channel, amount, null, null, T0, null);
    }

    public InMemoryPriceBook tiers(String sku, TierMode mode, List<Tier> tiers) {
        PriceRecord base = prices.stream().filter(p -> p.listType() == ListType.LIST && p.priceListCode().startsWith("LIST") && p.amount() != null)
                .filter(p -> pSku.get(p.id()).equals(sku)).findFirst().orElseThrow();
        prices.remove(base);
        prices.add(new PriceRecord(base.id(), 0, base.priceListCode(), base.listType(), base.zone(), base.country(), base.channel(),
                base.currency(), base.priority(), base.uom(), base.amount(), base.effectiveFrom(), base.effectiveTo(), "ACTIVE",
                mode, tiers, null, null, "CR-TEST"));
        return this;
    }

    public InMemoryPriceBook promo(String sku, String zone, String channel, String amount, Instant from, Instant to) {
        return add(sku, ListType.PROMO, "PROMO-" + channel, zone, channel, amount, "TPR", "PE-1", from, to);
    }

    public InMemoryPriceBook contract(String account, String contractId, String sku, String category, ContractMethod m,
                                      String value, String floor, boolean exclusive, Instant from, Instant to) {
        contracts.add(new ContractLineView(contractId, account, exclusive, "INR", "ACTIVE", from, to, contracts.size() + 1,
                sku, category, m, new BigDecimal(value), floor == null ? null : new BigDecimal(floor)));
        return this;
    }

    public InMemoryPriceBook cost(String sku, String cost) {
        costs.put(sku, new BigDecimal(cost));
        return this;
    }

    public InMemoryPriceBook lowestPrior(String v) {
        lowestPrior = new BigDecimal(v);
        return this;
    }

    private final Map<UUID, String> pSku = new HashMap<>();

    private InMemoryPriceBook add(String sku, ListType type, String code, String zone, String channel, String amount,
                                  String promoType, String promoEvent, Instant from, Instant to) {
        String country = zone == null ? "IN" : zones.get(zone).country();
        String currency = zone == null ? "INR" : zones.get(zone).currency();
        UUID id = UUID.randomUUID();
        pSku.put(id, sku);
        prices.add(new PriceRecord(id, 0, code, type, zone, country, channel, currency, 100, "EA", new BigDecimal(amount),
                from, to, "ACTIVE", null, null, promoEvent, promoType, "CR-TEST"));
        return this;
    }

    @Override public Optional<ZoneInfo> zone(String zoneCode) { return Optional.ofNullable(zones.get(zoneCode)); }
    @Override public Optional<String> zoneOfStore(String storeId, Instant asOf) { return Optional.of("IN-SOUTH-Z1"); }
    @Override public Optional<ItemInfo> item(String sku) { return Optional.ofNullable(items.get(sku)); }
    @Override public List<PriceRecord> prices(String sku, String uom) {
        return prices.stream().filter(p -> sku.equals(pSku.get(p.id())) && uom.equals(p.uom())).toList();
    }
    @Override public List<ContractLineView> contractLines(String accountId) {
        return contracts.stream().filter(c -> c.accountId().equals(accountId)).toList();
    }
    @Override public boolean accountExists(String accountId) { return accountId.startsWith("B2B-"); }
    @Override public Optional<BigDecimal> cost(String sku, Instant asOf) { return Optional.ofNullable(costs.get(sku)); }
    @Override public Optional<BigDecimal> lowestPrior30d(String sku, String zone, String channel, Instant start) { return Optional.ofNullable(lowestPrior); }
}
