package com.retail.pricing.repo;

import com.retail.pricing.config.PricingProperties;
import com.retail.pricing.domain.Enums.ContractMethod;
import com.retail.pricing.domain.model.Model.ContractLineView;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** B2B contracts (FR-014, FRD §8.3). Validity dates are inclusive and interpreted in the business time zone. */
@Repository
public class ContractRepository {

    public record ContractRow(String id, String accountId, String accountName, LocalDate validFrom, LocalDate validTo, String currency,
                              boolean exclusive, String status, int version, String createdBy, String approvedBy) {}

    public record LineRow(int lineNo, String sku, String itemName, String categoryPath, ContractMethod method, BigDecimal value, BigDecimal floorAmount) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ZoneId zone;

    public ContractRepository(NamedParameterJdbcTemplate jdbc, PricingProperties props) {
        this.jdbc = jdbc;
        this.zone = props.zone();
    }

    public List<ContractLineView> linesForAccount(String accountId) {
        return jdbc.query("""
                SELECT c.*, l.line_no, l.sku, l.category_path, l.method, l.value, l.floor_amount
                  FROM pricing.contract c JOIN pricing.contract_line l ON l.contract_id = c.id
                 WHERE c.account_id = :a AND c.status IN ('APPROVED','ACTIVE','EXPIRED')""", Map.of("a", accountId), (rs, i) ->
                new ContractLineView(rs.getString("id"), rs.getString("account_id"), rs.getBoolean("exclusive"), rs.getString("currency").trim(),
                        rs.getString("status"),
                        rs.getDate("valid_from").toLocalDate().atStartOfDay(zone).toInstant(),
                        rs.getDate("valid_to").toLocalDate().plusDays(1).atStartOfDay(zone).toInstant(),
                        rs.getInt("line_no"), rs.getString("sku"), rs.getString("category_path"),
                        ContractMethod.valueOf(rs.getString("method")), rs.getBigDecimal("value"), rs.getBigDecimal("floor_amount")));
    }

    private static final String SELECT = """
            SELECT c.*, a.name AS account_name FROM pricing.contract c JOIN pricing.customer_account a ON a.account_id = c.account_id
            """;

    private ContractRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ContractRow(rs.getString("id"), rs.getString("account_id"), rs.getString("account_name"),
                rs.getDate("valid_from").toLocalDate(), rs.getDate("valid_to").toLocalDate(), rs.getString("currency").trim(),
                rs.getBoolean("exclusive"), rs.getString("status"), rs.getInt("version"), rs.getString("created_by"), rs.getString("approved_by"));
    }

    public List<ContractRow> list(String accountId, Integer expiringWithinDays, LocalDate today) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        MapSqlParameterSource p = new MapSqlParameterSource();
        if (accountId != null && !accountId.isBlank()) {
            where.append(" AND c.account_id = :a");
            p.addValue("a", accountId);
        }
        if (expiringWithinDays != null) {
            where.append(" AND c.status IN ('ACTIVE','APPROVED') AND c.valid_to BETWEEN :today AND :until");
            p.addValue("today", java.sql.Date.valueOf(today)).addValue("until", java.sql.Date.valueOf(today.plusDays(expiringWithinDays)));
        }
        return jdbc.query(SELECT + where + " ORDER BY c.valid_to, c.id", p, (rs, i) -> row(rs));
    }

    public Optional<ContractRow> get(String id) {
        return jdbc.query(SELECT + " WHERE c.id = :id", Map.of("id", id), (rs, i) -> row(rs)).stream().findFirst();
    }

    public List<LineRow> lines(String id) {
        return jdbc.query("""
                SELECT l.*, i.name AS item_name FROM pricing.contract_line l LEFT JOIN pricing.item i ON i.sku = l.sku
                 WHERE l.contract_id = :id ORDER BY l.line_no""", Map.of("id", id), (rs, i) ->
                new LineRow(rs.getInt("line_no"), rs.getString("sku"), rs.getString("item_name"), rs.getString("category_path"),
                        ContractMethod.valueOf(rs.getString("method")), rs.getBigDecimal("value"), rs.getBigDecimal("floor_amount")));
    }

    public String nextId(int year) {
        Integer n = jdbc.queryForObject("SELECT count(*) + 1 FROM pricing.contract WHERE id LIKE :p", Map.of("p", "CT-" + year + "-%"), Integer.class);
        String id;
        int k = n == null ? 1 : n;
        do {
            id = String.format("CT-%d-%04d", year, k++);
        } while (get(id).isPresent());
        return id;
    }

    public void insert(ContractRow c, List<LineRow> lines) {
        jdbc.update("""
                INSERT INTO pricing.contract (id, account_id, valid_from, valid_to, currency, exclusive, status, created_by)
                VALUES (:id, :a, :f, :t, :cur, :ex, 'DRAFT', :by)""",
                new MapSqlParameterSource("id", c.id()).addValue("a", c.accountId()).addValue("f", java.sql.Date.valueOf(c.validFrom()))
                        .addValue("t", java.sql.Date.valueOf(c.validTo())).addValue("cur", c.currency()).addValue("ex", c.exclusive())
                        .addValue("by", c.createdBy()));
        insertLines(c.id(), lines);
    }

    public void insertLines(String contractId, List<LineRow> lines) {
        for (LineRow l : lines) {
            jdbc.update("""
                    INSERT INTO pricing.contract_line (contract_id, line_no, sku, category_path, method, value, floor_amount)
                    VALUES (:id, :n, :s, :c, :m, :v, :f)""",
                    new MapSqlParameterSource("id", contractId).addValue("n", l.lineNo()).addValue("s", l.sku()).addValue("c", l.categoryPath())
                            .addValue("m", l.method().name()).addValue("v", l.value()).addValue("f", l.floorAmount()));
        }
    }

    public int maxLineNo(String contractId) {
        Integer n = jdbc.queryForObject("SELECT coalesce(max(line_no), 0) FROM pricing.contract_line WHERE contract_id = :id", Map.of("id", contractId), Integer.class);
        return n == null ? 0 : n;
    }

    public int updateStatus(String id, String status, String approvedBy, int expectedVersion) {
        return jdbc.update("""
                UPDATE pricing.contract SET status = :st, approved_by = coalesce(:ab, approved_by), version = version + 1
                 WHERE id = :id AND version = :v""",
                new MapSqlParameterSource("id", id).addValue("st", status).addValue("ab", approvedBy).addValue("v", expectedVersion));
    }

    /** Derives ACTIVE / EXPIRED from the validity window (FRD §8.3). Returns the contracts that changed. */
    public List<ContractRow> deriveStatuses(LocalDate today) {
        List<String> ids = jdbc.queryForList("""
                UPDATE pricing.contract SET status = CASE WHEN valid_to < :d THEN 'EXPIRED' ELSE 'ACTIVE' END, version = version + 1
                 WHERE (status = 'APPROVED' AND valid_from <= :d) OR (status IN ('ACTIVE','APPROVED','SUSPENDED') AND valid_to < :d)
                RETURNING id""", Map.of("d", java.sql.Date.valueOf(today)), String.class);
        return ids.stream().map(this::get).flatMap(Optional::stream).toList();
    }
}
