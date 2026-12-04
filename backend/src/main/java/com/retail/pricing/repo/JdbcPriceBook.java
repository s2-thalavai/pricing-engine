package com.retail.pricing.repo;

import com.retail.pricing.config.AppConfig;
import com.retail.pricing.domain.model.Model.ContractLineView;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.ZoneInfo;
import com.retail.pricing.domain.resolution.PriceBook;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * Resolver read port backed by PostgreSQL with a Caffeine L1 cache (ADR-005). Entries expire after 30 s and are
 * evicted explicitly by {@link com.retail.pricing.service.CacheEvictor} when prices activate or contracts change.
 * Price lists are cached per SKU/UoM independent of time, so as-of queries (FR-056) hit the same entry.
 */
@Component
public class JdbcPriceBook implements PriceBook {

    private final ReferenceRepository ref;
    private final PriceRepository prices;
    private final ContractRepository contracts;
    private final NamedParameterJdbcTemplate jdbc;

    public JdbcPriceBook(ReferenceRepository ref, PriceRepository prices, ContractRepository contracts, NamedParameterJdbcTemplate jdbc) {
        this.ref = ref;
        this.prices = prices;
        this.contracts = contracts;
        this.jdbc = jdbc;
    }

    @Override
    @Cacheable(AppConfig.CACHE_ZONES)
    public Optional<ZoneInfo> zone(String zoneCode) {
        return ref.zone(zoneCode);
    }

    @Override
    public Optional<String> zoneOfStore(String storeId, Instant asOf) {
        return ref.storeZone(storeId, asOf).map(ReferenceRepository.StoreZone::zone);
    }

    @Override
    @Cacheable(AppConfig.CACHE_ITEMS)
    public Optional<ItemInfo> item(String sku) {
        return ref.item(sku);
    }

    @Override
    @Cacheable(value = AppConfig.CACHE_PRICES, key = "#sku + '|' + #uom")
    public List<PriceRecord> prices(String sku, String uom) {
        return prices.pricesFor(sku, uom);
    }

    @Override
    @Cacheable(AppConfig.CACHE_CONTRACTS)
    public List<ContractLineView> contractLines(String accountId) {
        return contracts.linesForAccount(accountId);
    }

    @Override
    @Cacheable(AppConfig.CACHE_ACCOUNTS)
    public boolean accountExists(String accountId) {
        return ref.accountExists(accountId);
    }

    @Override
    public Optional<BigDecimal> cost(String sku, Instant asOf) {
        return ref.cost(sku, asOf);
    }

    /** BR-11: the lowest price live at any moment in [start − 30 d, start). */
    @Override
    public Optional<BigDecimal> lowestPrior30d(String sku, String zone, String channel, Instant reductionStart) {
        return jdbc.queryForList("""
                SELECT min(p.amount) FROM pricing.price p
                  JOIN pricing.price_list pl ON pl.id = p.price_list_id
                  JOIN pricing.price_zone z ON z.code = :z
                 WHERE p.sku = :s AND p.status IN ('ACTIVE','EXPIRED','SUPERSEDED')
                   AND (pl.zone_code = z.code OR (pl.zone_code IS NULL AND pl.country = z.country))
                   AND (pl.channel = :c OR pl.channel = 'ALL') AND pl.currency = z.currency
                   AND p.effective_from < :start
                   AND (p.effective_to IS NULL OR p.effective_to > :windowStart)""",
                new MapSqlParameterSource("s", sku).addValue("z", zone).addValue("c", channel)
                        .addValue("start", Db.ts(reductionStart)).addValue("windowStart", Db.ts(reductionStart.minus(30, ChronoUnit.DAYS))),
                BigDecimal.class).stream().filter(java.util.Objects::nonNull).findFirst();
    }
}
