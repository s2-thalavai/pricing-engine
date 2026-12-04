package com.retail.pricing.repo;

import com.retail.pricing.domain.Enums.ListType;
import com.retail.pricing.domain.Enums.TierMode;
import com.retail.pricing.domain.model.Model.PriceRecord;
import com.retail.pricing.domain.model.Model.Tier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Price records (FR-010…FR-013, FR-060). Writes are only performed by the CR workflow and the activation scheduler. */
@Repository
public class PriceRepository {

    /** Row used by the scheduler and the CR workflow. */
    public record PriceRow(UUID id, long priceListId, String priceListCode, String zone, String country, String channel,
                           String currency, String listType, String sku, String uom, BigDecimal amount, Instant effectiveFrom,
                           Instant effectiveTo, String status, String promoType, String changeRequestId, UUID supersededBy) {}

    private static final String ROW_SELECT = """
            SELECT p.*, pl.code AS pl_code, pl.zone_code, pl.country, pl.channel, pl.currency, pl.type AS list_type, pl.priority
              FROM pricing.price p JOIN pricing.price_list pl ON pl.id = p.price_list_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public PriceRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private PriceRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        String sup = rs.getString("superseded_by");
        return new PriceRow(UUID.fromString(rs.getString("id")), rs.getLong("price_list_id"), rs.getString("pl_code"),
                rs.getString("zone_code"), rs.getString("country").trim(), rs.getString("channel"), rs.getString("currency").trim(),
                rs.getString("list_type"), rs.getString("sku"), rs.getString("uom"), rs.getBigDecimal("amount"),
                Db.instant(rs, "effective_from"), Db.instant(rs, "effective_to"), rs.getString("status"),
                rs.getString("promo_type"), rs.getString("change_request_id"), sup == null ? null : UUID.fromString(sup));
    }

    /** All non-draft prices for the SKU/UoM with their tiers; used by the resolver (cached by JdbcPriceBook). */
    public List<PriceRecord> pricesFor(String sku, String uom) {
        Map<UUID, List<Tier>> tiers = new HashMap<>();
        jdbc.query("""
                SELECT t.* FROM pricing.price_tier t JOIN pricing.price p ON p.id = t.price_id
                 WHERE p.sku = :s AND p.uom = :u ORDER BY t.price_id, t.min_qty""", Map.of("s", sku, "u", uom), rs -> {
            tiers.computeIfAbsent(UUID.fromString(rs.getString("price_id")), k -> new ArrayList<>())
                    .add(new Tier(rs.getBigDecimal("min_qty"), rs.getBigDecimal("amount"), rs.getBigDecimal("pct_off")));
        });
        return jdbc.query(ROW_SELECT + """
                 WHERE p.sku = :s AND p.uom = :u AND p.status IN ('SCHEDULED','ACTIVE','EXPIRED','SUPERSEDED')
                 ORDER BY p.effective_from""", Map.of("s", sku, "u", uom), (rs, i) -> {
            UUID id = UUID.fromString(rs.getString("id"));
            String tm = rs.getString("tier_mode");
            String zone = rs.getString("zone_code");
            return new PriceRecord(id, rs.getInt("version"), rs.getString("pl_code"), ListType.valueOf(rs.getString("list_type")),
                    zone, rs.getString("country").trim(), rs.getString("channel"), rs.getString("currency").trim(), rs.getInt("priority"),
                    rs.getString("uom"), rs.getBigDecimal("amount"), Db.instant(rs, "effective_from"), Db.instant(rs, "effective_to"),
                    rs.getString("status"), tm == null ? null : TierMode.valueOf(tm), tiers.getOrDefault(id, List.of()),
                    rs.getString("promo_event_id"), rs.getString("promo_type"), rs.getString("change_request_id"));
        });
    }

    public Optional<PriceRow> byId(UUID id) {
        return jdbc.query(ROW_SELECT + " WHERE p.id = :id", Map.of("id", id), (rs, i) -> row(rs)).stream().findFirst();
    }

    public List<Tier> tiers(UUID priceId) {
        return jdbc.query("SELECT * FROM pricing.price_tier WHERE price_id = :id ORDER BY min_qty", Map.of("id", priceId),
                (rs, i) -> new Tier(rs.getBigDecimal("min_qty"), rs.getBigDecimal("amount"), rs.getBigDecimal("pct_off")));
    }

    public Optional<String> tierMode(UUID priceId) {
        return jdbc.queryForList("SELECT tier_mode FROM pricing.price WHERE id = :id", Map.of("id", priceId), String.class).stream()
                .filter(java.util.Objects::nonNull).findFirst();
    }

    /** The live price for (list, SKU, UoM) at the instant — the "current" price shown in authoring. */
    public Optional<PriceRow> liveAt(long priceListId, String sku, String uom, Instant at) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.price_list_id = :pl AND p.sku = :s AND p.uom = :u AND p.status IN ('ACTIVE','SCHEDULED')
                   AND p.effective_from <= :t AND (p.effective_to IS NULL OR p.effective_to > :t)
                 ORDER BY p.effective_from DESC LIMIT 1""",
                params(priceListId, sku, uom).addValue("t", Db.ts(at)), (rs, i) -> row(rs)).stream().findFirst();
    }

    /** The open-ended live price that FR-012 will auto-truncate at {@code from}. */
    public Optional<PriceRow> openEndedBefore(long priceListId, String sku, String uom, Instant from) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.price_list_id = :pl AND p.sku = :s AND p.uom = :u AND p.status IN ('ACTIVE','SCHEDULED')
                   AND p.effective_to IS NULL AND p.effective_from < :f LIMIT 1""",
                params(priceListId, sku, uom).addValue("f", Db.ts(from)), (rs, i) -> row(rs)).stream().findFirst();
    }

    /** BR-01 overlap ignoring the open-ended price that will be auto-truncated. */
    public boolean overlapsExisting(long priceListId, String sku, String uom, Instant from, Instant to) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM pricing.price p
                 WHERE p.price_list_id = :pl AND p.sku = :s AND p.uom = :u AND p.status IN ('ACTIVE','SCHEDULED')
                   AND tstzrange(p.effective_from, p.effective_to) && tstzrange(CAST(:f AS timestamptz), CAST(:to AS timestamptz))
                   AND NOT (p.effective_to IS NULL AND p.effective_from < :f)""",
                params(priceListId, sku, uom).addValue("f", Db.ts(from)).addValue("to", Db.ts(to)), Integer.class);
        return n != null && n > 0;
    }

    /** Live prices that intersect [from, ∞) — used by rollback to clear the way for the restored price. */
    public List<PriceRow> liveFrom(long priceListId, String sku, String uom, Instant from) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.price_list_id = :pl AND p.sku = :s AND p.uom = :u AND p.status IN ('ACTIVE','SCHEDULED')
                   AND (p.effective_to IS NULL OR p.effective_to > :f)""",
                params(priceListId, sku, uom).addValue("f", Db.ts(from)), (rs, i) -> row(rs));
    }

    public void truncate(UUID id, Instant to, UUID supersededBy) {
        jdbc.update("UPDATE pricing.price SET effective_to = :to, superseded_by = :sb, version = version + 1 WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("to", Db.ts(to)).addValue("sb", supersededBy));
    }

    public void cancel(UUID id) {
        jdbc.update("UPDATE pricing.price SET status = 'CANCELLED', version = version + 1 WHERE id = :id", Map.of("id", id));
    }

    public void insert(UUID id, long priceListId, String sku, String uom, BigDecimal amount, Instant from, Instant to,
                       String tierMode, List<Tier> tiers, String promoEventId, String promoType, String crId, int lineNo, String createdBy) {
        jdbc.update("""
                INSERT INTO pricing.price (id, price_list_id, sku, uom, amount, effective_from, effective_to, status, tier_mode,
                                           promo_event_id, promo_type, change_request_id, cr_line_no, created_by)
                VALUES (:id, :pl, :s, :u, :a, :f, :to, 'SCHEDULED', :tm, :pe, :pt, :cr, :ln, :by)""",
                params(priceListId, sku, uom).addValue("id", id).addValue("a", amount).addValue("f", Db.ts(from)).addValue("to", Db.ts(to))
                        .addValue("tm", tierMode).addValue("pe", promoEventId).addValue("pt", promoType).addValue("cr", crId)
                        .addValue("ln", lineNo).addValue("by", createdBy));
        if (tiers != null) {
            for (Tier t : tiers) {
                jdbc.update("INSERT INTO pricing.price_tier (price_id, min_qty, amount, pct_off) VALUES (:id, :q, :a, :p)",
                        new MapSqlParameterSource("id", id).addValue("q", t.minQty()).addValue("a", t.amount()).addValue("p", t.pctOff()));
            }
        }
    }

    // ---------------------------------------------------------------- scheduler (FR-060)

    /** Locks due SCHEDULED prices; SKIP LOCKED lets several publisher pods work without double activation. */
    public List<PriceRow> lockDueActivations(Instant now, int limit) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.status = 'SCHEDULED' AND p.effective_from <= :now
                 ORDER BY p.effective_from LIMIT :lim FOR UPDATE OF p SKIP LOCKED""",
                new MapSqlParameterSource("now", Db.ts(now)).addValue("lim", limit), (rs, i) -> row(rs));
    }

    public List<PriceRow> lockDueExpiries(Instant now, int limit) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.status = 'ACTIVE' AND p.effective_to IS NOT NULL AND p.effective_to <= :now
                 ORDER BY p.effective_to LIMIT :lim FOR UPDATE OF p SKIP LOCKED""",
                new MapSqlParameterSource("now", Db.ts(now)).addValue("lim", limit), (rs, i) -> row(rs));
    }

    public void setStatus(UUID id, String status) {
        jdbc.update("UPDATE pricing.price SET status = :st, version = version + 1 WHERE id = :id", Map.of("st", status, "id", id));
    }

    /** Previous price of the same list/SKU/UoM that ended exactly where this one starts. */
    public Optional<BigDecimal> predecessorAmount(PriceRow p) {
        return jdbc.queryForList("""
                SELECT amount FROM pricing.price WHERE price_list_id = :pl AND sku = :s AND uom = :u AND id <> :id
                   AND (superseded_by = :id OR effective_to = :f) AND status <> 'CANCELLED'
                 ORDER BY effective_from DESC LIMIT 1""",
                params(p.priceListId(), p.sku(), p.uom()).addValue("id", p.id()).addValue("f", Db.ts(p.effectiveFrom())), BigDecimal.class)
                .stream().findFirst();
    }

    public int countScheduledForCr(String crId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM pricing.price WHERE change_request_id = :cr AND status = 'SCHEDULED'",
                Map.of("cr", crId), Integer.class);
        return n == null ? 0 : n;
    }

    /** Prices that start in [from, to) — the price change report (FR-073). */
    public List<PriceRow> changesBetween(Instant from, Instant to) {
        return jdbc.query(ROW_SELECT + """
                 WHERE p.effective_from >= :f AND p.effective_from < :t AND p.status <> 'CANCELLED'
                 ORDER BY p.effective_from, p.sku""",
                new MapSqlParameterSource("f", Db.ts(from)).addValue("t", Db.ts(to)), (rs, i) -> row(rs));
    }

    private static MapSqlParameterSource params(long priceListId, String sku, String uom) {
        return new MapSqlParameterSource("pl", priceListId).addValue("s", sku).addValue("u", uom);
    }
}
