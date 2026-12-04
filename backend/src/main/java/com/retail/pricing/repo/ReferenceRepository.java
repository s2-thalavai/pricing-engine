package com.retail.pricing.repo;

import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.model.Model.ItemInfo;
import com.retail.pricing.domain.model.Model.PriceListInfo;
import com.retail.pricing.domain.model.Model.ZoneInfo;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Reference data and read-only projections (FR-001…FR-005). */
@Repository
public class ReferenceRepository {

    public record StoreZone(String storeId, String zone, Instant validFrom) {}

    public record SalesRow(String sku, String zone, BigDecimal units, String snapshotVersion) {}

    private final NamedParameterJdbcTemplate jdbc;

    public ReferenceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<ZoneInfo> ZONE = (rs, i) -> new ZoneInfo(rs.getString("code"), rs.getString("name"),
            rs.getString("country"), rs.getString("currency"));

    private static final RowMapper<PriceListInfo> PRICE_LIST = (rs, i) -> new PriceListInfo(rs.getLong("id"), rs.getString("code"),
            rs.getString("name"), ListType.valueOf(rs.getString("type")), rs.getString("currency"), rs.getString("channel"),
            rs.getString("zone_code"), rs.getString("country"), rs.getInt("priority"), rs.getString("status"));

    public Map<String, Integer> currencies() {
        Map<String, Integer> m = new HashMap<>();
        jdbc.query("SELECT code, minor_units FROM pricing.currency", rs -> { m.put(rs.getString(1).trim(), rs.getInt(2)); });
        return m;
    }

    public List<ZoneInfo> zones() {
        return jdbc.query("SELECT * FROM pricing.price_zone WHERE status = 'ACTIVE' ORDER BY code", ZONE);
    }

    public Optional<ZoneInfo> zone(String code) {
        return jdbc.query("SELECT * FROM pricing.price_zone WHERE code = :c", Map.of("c", code), ZONE).stream().findFirst();
    }

    /** Store-to-zone mapping effective at asOf (FR-001). */
    public Optional<StoreZone> storeZone(String storeId, Instant asOf) {
        return jdbc.query("""
                SELECT store_id, zone_code, valid_from FROM pricing.store_zone
                 WHERE store_id = :s AND valid_from <= :t ORDER BY valid_from DESC LIMIT 1""",
                new MapSqlParameterSource("s", storeId).addValue("t", Db.ts(asOf)),
                (rs, i) -> new StoreZone(rs.getString(1), rs.getString(2), Db.instant(rs, "valid_from"))).stream().findFirst();
    }

    public List<StoreZone> stores() {
        return jdbc.query("SELECT DISTINCT ON (store_id) store_id, zone_code, valid_from FROM pricing.store_zone ORDER BY store_id, valid_from DESC",
                (rs, i) -> new StoreZone(rs.getString(1), rs.getString(2), Db.instant(rs, "valid_from")));
    }

    public List<String> storesInZone(String zone) {
        return jdbc.queryForList("""
                SELECT store_id FROM (SELECT DISTINCT ON (store_id) store_id, zone_code FROM pricing.store_zone
                 WHERE valid_from <= now() ORDER BY store_id, valid_from DESC) s WHERE zone_code = :z ORDER BY store_id""",
                Map.of("z", zone), String.class);
    }

    public Optional<ItemInfo> item(String sku) {
        List<ItemInfo> items = items("WHERE i.sku = :sku", new MapSqlParameterSource("sku", sku));
        return items.stream().findFirst();
    }

    public List<ItemInfo> searchItems(String q, int limit) {
        String like = q == null || q.isBlank() ? "%" : "%" + q.toUpperCase() + "%";
        return items("WHERE upper(i.sku) LIKE :q OR upper(i.name) LIKE :q OR upper(i.category_path) LIKE :q ORDER BY i.sku LIMIT " + Math.min(limit, 200),
                new MapSqlParameterSource("q", like));
    }

    /** Items under any of the category prefixes; all items when the list is empty. */
    public List<ItemInfo> itemsInCategories(List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) return items("ORDER BY i.sku", new MapSqlParameterSource());
        StringBuilder where = new StringBuilder("WHERE ");
        MapSqlParameterSource p = new MapSqlParameterSource();
        for (int k = 0; k < prefixes.size(); k++) {
            if (k > 0) where.append(" OR ");
            where.append("(i.category_path = :c").append(k).append(" OR i.category_path LIKE :l").append(k).append(")");
            p.addValue("c" + k, prefixes.get(k)).addValue("l" + k, prefixes.get(k) + "/%");
        }
        return items(where + " ORDER BY i.sku", p);
    }

    private List<ItemInfo> items(String whereOrder, MapSqlParameterSource p) {
        Map<String, ItemInfo> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT i.*, r.country, r.mrp, r.map_price FROM pricing.item i
                  LEFT JOIN pricing.item_regulatory_price r ON r.sku = i.sku
                """ + whereOrder.replace("ORDER BY i.sku", "ORDER BY i.sku, r.country"), p, rs -> {
            String sku = rs.getString("sku");
            ItemInfo it = out.computeIfAbsent(sku, k -> {
                try {
                    return new ItemInfo(sku, rs.getString("name"), rs.getString("base_uom"), rs.getString("category_path"),
                            rs.getBoolean("tax_inclusive"), new HashMap<>(), new HashMap<>());
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            String country = rs.getString("country");
            if (country != null) {
                if (rs.getBigDecimal("mrp") != null) it.mrpByCountry().put(country.trim(), rs.getBigDecimal("mrp"));
                if (rs.getBigDecimal("map_price") != null) it.mapByCountry().put(country.trim(), rs.getBigDecimal("map_price"));
            }
        });
        return List.copyOf(out.values());
    }

    public List<PriceListInfo> priceLists() {
        return jdbc.query("SELECT * FROM pricing.price_list ORDER BY code", PRICE_LIST);
    }

    public Optional<PriceListInfo> priceList(String code) {
        return jdbc.query("SELECT * FROM pricing.price_list WHERE code = :c", Map.of("c", code), PRICE_LIST).stream().findFirst();
    }

    public List<Map<String, Object>> accounts() {
        return jdbc.queryForList("SELECT account_id AS \"accountId\", name, status, credit_status AS \"creditStatus\" FROM pricing.customer_account ORDER BY account_id", Map.of());
    }

    public Optional<String> accountName(String accountId) {
        return jdbc.queryForList("SELECT name FROM pricing.customer_account WHERE account_id = :a", Map.of("a", accountId), String.class).stream().findFirst();
    }

    public boolean accountExists(String accountId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM pricing.customer_account WHERE account_id = :a", Map.of("a", accountId), Integer.class);
        return n != null && n > 0;
    }

    public Optional<BigDecimal> cost(String sku, Instant asOf) {
        return jdbc.queryForList("SELECT cost FROM pricing.item_cost WHERE sku = :s AND valid_from <= :t ORDER BY valid_from DESC LIMIT 1",
                new MapSqlParameterSource("s", sku).addValue("t", Db.ts(asOf)), BigDecimal.class).stream().findFirst();
    }

    public Optional<BigDecimal> competitorMedian(String sku, String zone) {
        return jdbc.queryForList("SELECT median_amount FROM pricing.competitor_price WHERE sku = :s AND zone_code = :z",
                Map.of("s", sku, "z", zone), BigDecimal.class).stream().findFirst();
    }

    /** Competitor median for a price list: its own zone, or the first zone of its country for national lists. */
    public Optional<BigDecimal> competitorMedianForList(String sku, PriceListInfo pl) {
        if (pl.zone() != null) return competitorMedian(sku, pl.zone());
        return jdbc.queryForList("""
                SELECT c.median_amount FROM pricing.competitor_price c JOIN pricing.price_zone z ON z.code = c.zone_code
                 WHERE c.sku = :s AND z.country = :country ORDER BY c.zone_code LIMIT 1""",
                Map.of("s", sku, "country", pl.country()), BigDecimal.class).stream().findFirst();
    }

    public Optional<SalesRow> sales(String sku, String zone) {
        return jdbc.query("SELECT * FROM pricing.item_sales_13w WHERE sku = :s AND zone_code = :z", Map.of("s", sku, "z", zone),
                (rs, i) -> new SalesRow(rs.getString("sku"), rs.getString("zone_code"), rs.getBigDecimal("units"), rs.getString("snapshot_version")))
                .stream().findFirst();
    }

    /** Deepest category_prefix that matches the item's category for the elasticity version. */
    public Optional<BigDecimal> elasticity(String categoryPath, String version) {
        return jdbc.queryForList("""
                SELECT coefficient FROM pricing.category_elasticity
                 WHERE version = :v AND (:c = category_prefix OR :c LIKE category_prefix || '/%')
                 ORDER BY length(category_prefix) DESC LIMIT 1""",
                Map.of("v", version, "c", categoryPath), BigDecimal.class).stream().findFirst();
    }

    public String latestElasticityVersion() {
        List<String> v = jdbc.queryForList("SELECT max(version) FROM pricing.category_elasticity", Map.of(), String.class);
        return v.isEmpty() || v.get(0) == null ? "v1" : v.get(0);
    }

    public List<String> categories() {
        return jdbc.queryForList("""
                SELECT DISTINCT p FROM (
                  SELECT split_part(category_path, '/', 1) AS p FROM pricing.item
                  UNION SELECT split_part(category_path, '/', 1) || '/' || split_part(category_path, '/', 2) FROM pricing.item
                   WHERE split_part(category_path, '/', 2) <> '') x ORDER BY p""", Map.of(), String.class);
    }
}
