package com.retail.pricing.repo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.retail.pricing.domain.guardrail.GuardrailTypes.CheckResult;
import com.retail.pricing.domain.model.Model.Tier;
import com.retail.pricing.domain.workflow.CrStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Change requests, their lines and approvals (FR-019, FR-033, FR-034). */
@Repository
public class ChangeRequestRepository {

    public record CrRow(String id, String title, String description, String reasonCode, CrStatus status, int lineCount,
                        BigDecimal avgChangePct, BigDecimal maxAbsChangePct, int warnCount, int blockCount,
                        List<String> requiredApprovals, int approvalRound, String simulationId, String rollbackOf, String rolledBackBy,
                        String createdBy, Instant createdAt, Instant submittedAt, Instant updatedAt, int version) {}

    public record LineRow(String crId, int lineNo, String priceListCode, String sku, String uom, BigDecimal amount,
                          Instant effectiveFrom, Instant effectiveTo, boolean effectiveNow, String tierMode, List<Tier> tiers,
                          String promoEventId, BigDecimal currentAmount, BigDecimal changePct, BigDecimal marginPct,
                          List<CheckResult> checks, String worstResult, UUID previousPriceId, UUID newPriceId, boolean restoreNone) {}

    public record ApprovalRow(String group, String decidedBy, String decision, String comment, Instant decidedAt, int round) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Json json;

    public ChangeRequestRepository(NamedParameterJdbcTemplate jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private CrRow cr(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new CrRow(rs.getString("id"), rs.getString("title"), rs.getString("description"), rs.getString("reason_code"),
                CrStatus.valueOf(rs.getString("status")), rs.getInt("line_count"), rs.getBigDecimal("avg_change_pct"),
                rs.getBigDecimal("max_abs_change_pct"), rs.getInt("warn_count"), rs.getInt("block_count"),
                Json.stringArray(rs, "required_approvals"), rs.getInt("approval_round"), rs.getString("simulation_id"),
                rs.getString("rollback_of"), rs.getString("rolled_back_by"), rs.getString("created_by"),
                Db.instant(rs, "created_at"), Db.instant(rs, "submitted_at"), Db.instant(rs, "updated_at"), rs.getInt("version"));
    }

    public String nextId(YearMonth ym) {
        Long n = jdbc.queryForObject("SELECT nextval('pricing.change_request_seq')", Map.of(), Long.class);
        return String.format("CR-%04d-%02d-%04d", ym.getYear(), ym.getMonthValue(), n % 10000);
    }

    public void insert(String id, String title, String description, String reasonCode, String createdBy, String rollbackOf) {
        jdbc.update("""
                INSERT INTO pricing.change_request (id, title, description, reason_code, status, created_by, rollback_of)
                VALUES (:id, :t, :d, :r, 'DRAFT', :by, :rb)""",
                new MapSqlParameterSource("id", id).addValue("t", title).addValue("d", description).addValue("r", reasonCode)
                        .addValue("by", createdBy).addValue("rb", rollbackOf));
    }

    public Optional<CrRow> find(String id) {
        return jdbc.query("SELECT * FROM pricing.change_request WHERE id = :id", Map.of("id", id), (rs, i) -> cr(rs)).stream().findFirst();
    }

    /** SELECT … FOR UPDATE so concurrent approvals on one CR serialise. */
    public Optional<CrRow> lock(String id) {
        return jdbc.query("SELECT * FROM pricing.change_request WHERE id = :id FOR UPDATE", Map.of("id", id), (rs, i) -> cr(rs)).stream().findFirst();
    }

    public List<CrRow> list(String status, String createdBy, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM pricing.change_request WHERE 1=1");
        MapSqlParameterSource p = new MapSqlParameterSource();
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ANY(string_to_array(:st, ','))");
            p.addValue("st", status);
        }
        if (createdBy != null && !createdBy.isBlank()) {
            sql.append(" AND created_by = :cb");
            p.addValue("cb", createdBy);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :lim OFFSET :off");
        p.addValue("lim", limit).addValue("off", offset);
        return jdbc.query(sql.toString(), p, (rs, i) -> cr(rs));
    }

    public int countByStatus(String status) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM pricing.change_request WHERE status = :s", Map.of("s", status), Integer.class);
        return n == null ? 0 : n;
    }

    /** Optimistic lock (E-06): bumps the version only when it still matches. */
    public void updateHeader(CrRow c, CrStatus status, int expectedVersion) {
        int n = jdbc.update("""
                UPDATE pricing.change_request SET status = :st, title = :t, description = :d, line_count = :lc, avg_change_pct = :avg,
                       max_abs_change_pct = :max, warn_count = :w, block_count = :b, required_approvals = coalesce(string_to_array(CAST(:req AS text), ','), '{}'),
                       approval_round = :round, simulation_id = :sim, rolled_back_by = :rbb,
                       submitted_at = CASE WHEN :st = 'SUBMITTED' THEN now() ELSE submitted_at END,
                       updated_at = now(), version = version + 1
                 WHERE id = :id AND version = :v""",
                new MapSqlParameterSource("id", c.id()).addValue("st", status.name()).addValue("t", c.title()).addValue("d", c.description())
                        .addValue("lc", c.lineCount()).addValue("avg", c.avgChangePct()).addValue("max", c.maxAbsChangePct())
                        .addValue("w", c.warnCount()).addValue("b", c.blockCount())
                        .addValue("req", c.requiredApprovals() == null || c.requiredApprovals().isEmpty() ? null : String.join(",", c.requiredApprovals()))
                        .addValue("round", c.approvalRound()).addValue("sim", c.simulationId()).addValue("rbb", c.rolledBackBy())
                        .addValue("v", expectedVersion));
        if (n == 0) throw new com.retail.pricing.domain.DomainException("VERSION_CONFLICT", "Change request " + c.id() + " was modified by someone else; reload and retry");
    }

    // ---------------------------------------------------------------- lines

    private LineRow line(java.sql.ResultSet rs) throws java.sql.SQLException {
        String prev = rs.getString("previous_price_id");
        String np = rs.getString("new_price_id");
        return new LineRow(rs.getString("cr_id"), rs.getInt("line_no"), rs.getString("price_list_code"), rs.getString("sku"), rs.getString("uom"),
                rs.getBigDecimal("amount"), Db.instant(rs, "effective_from"), Db.instant(rs, "effective_to"), rs.getBoolean("effective_now"),
                rs.getString("tier_mode"), json.read(rs.getString("tiers"), new TypeReference<List<Tier>>() {}),
                rs.getString("promo_event_id"), rs.getBigDecimal("current_amount"), rs.getBigDecimal("change_pct"), rs.getBigDecimal("margin_pct"),
                json.read(rs.getString("checks"), new TypeReference<List<CheckResult>>() {}), rs.getString("worst_result"),
                prev == null ? null : UUID.fromString(prev), np == null ? null : UUID.fromString(np), rs.getBoolean("restore_none"));
    }

    public List<LineRow> lines(String crId) {
        return jdbc.query("SELECT * FROM pricing.change_request_line WHERE cr_id = :id ORDER BY line_no", Map.of("id", crId), (rs, i) -> line(rs));
    }

    public int maxLineNo(String crId) {
        Integer n = jdbc.queryForObject("SELECT coalesce(max(line_no), 0) FROM pricing.change_request_line WHERE cr_id = :id", Map.of("id", crId), Integer.class);
        return n == null ? 0 : n;
    }

    public void upsertLine(LineRow l) {
        jdbc.update("""
                INSERT INTO pricing.change_request_line (cr_id, line_no, price_list_code, sku, uom, amount, effective_from, effective_to,
                    effective_now, tier_mode, tiers, promo_event_id, current_amount, change_pct, margin_pct, checks, worst_result,
                    previous_price_id, restore_none)
                VALUES (:cr, :n, :pl, :sku, :uom, :a, :f, :t, :now, :tm, CAST(:tiers AS jsonb), :pe, :cur, :chg, :mg, CAST(:checks AS jsonb), :worst, :prev, :rn)
                ON CONFLICT (cr_id, line_no) DO UPDATE SET price_list_code = EXCLUDED.price_list_code, sku = EXCLUDED.sku, uom = EXCLUDED.uom,
                    amount = EXCLUDED.amount, effective_from = EXCLUDED.effective_from, effective_to = EXCLUDED.effective_to,
                    effective_now = EXCLUDED.effective_now, tier_mode = EXCLUDED.tier_mode, tiers = EXCLUDED.tiers,
                    promo_event_id = EXCLUDED.promo_event_id, current_amount = EXCLUDED.current_amount, change_pct = EXCLUDED.change_pct,
                    margin_pct = EXCLUDED.margin_pct, checks = EXCLUDED.checks, worst_result = EXCLUDED.worst_result,
                    previous_price_id = EXCLUDED.previous_price_id, restore_none = EXCLUDED.restore_none""",
                new MapSqlParameterSource("cr", l.crId()).addValue("n", l.lineNo()).addValue("pl", l.priceListCode()).addValue("sku", l.sku())
                        .addValue("uom", l.uom()).addValue("a", l.amount()).addValue("f", Db.ts(l.effectiveFrom())).addValue("t", Db.ts(l.effectiveTo()))
                        .addValue("now", l.effectiveNow()).addValue("tm", l.tierMode())
                        .addValue("tiers", l.tiers() == null || l.tiers().isEmpty() ? null : json.write(l.tiers()))
                        .addValue("pe", l.promoEventId()).addValue("cur", l.currentAmount()).addValue("chg", l.changePct()).addValue("mg", l.marginPct())
                        .addValue("checks", json.write(l.checks() == null ? List.of() : l.checks())).addValue("worst", l.worstResult())
                        .addValue("prev", l.previousPriceId()).addValue("rn", l.restoreNone()));
    }

    public void deleteLine(String crId, int lineNo) {
        jdbc.update("DELETE FROM pricing.change_request_line WHERE cr_id = :cr AND line_no = :n", Map.of("cr", crId, "n", lineNo));
    }

    public void setLinePrices(String crId, int lineNo, UUID previous, UUID created) {
        jdbc.update("UPDATE pricing.change_request_line SET previous_price_id = coalesce(:p, previous_price_id), new_price_id = :np WHERE cr_id = :cr AND line_no = :n",
                new MapSqlParameterSource("cr", crId).addValue("n", lineNo).addValue("p", previous).addValue("np", created));
    }

    // ---------------------------------------------------------------- approvals

    public List<ApprovalRow> approvals(String crId) {
        return jdbc.query("SELECT * FROM pricing.approval WHERE cr_id = :id ORDER BY decided_at", Map.of("id", crId), (rs, i) ->
                new ApprovalRow(rs.getString("approver_group"), rs.getString("decided_by"), rs.getString("decision"), rs.getString("comment"),
                        Db.instant(rs, "decided_at"), rs.getInt("round")));
    }

    public void insertApproval(String crId, String group, String by, String decision, String comment, int round) {
        jdbc.update("""
                INSERT INTO pricing.approval (cr_id, approver_group, decided_by, decision, comment, round)
                VALUES (:cr, :g, :by, :d, :c, :r)""",
                new MapSqlParameterSource("cr", crId).addValue("g", group).addValue("by", by).addValue("d", decision)
                        .addValue("c", comment).addValue("r", round));
    }

    /** Guardrail BLOCK/WARN counts per code for lines touched in the window (dashboard). */
    public List<Map<String, Object>> guardrailCounts(Instant since) {
        return jdbc.queryForList("""
                SELECT c->>'code' AS code, c->>'result' AS result, count(*) AS n
                  FROM pricing.change_request_line l JOIN pricing.change_request r ON r.id = l.cr_id,
                       jsonb_array_elements(l.checks) c
                 WHERE r.updated_at >= :since AND c->>'result' IN ('WARN','BLOCK')
                 GROUP BY 1, 2 ORDER BY 3 DESC""", new MapSqlParameterSource("since", Db.ts(since)));
    }

    public List<Map<String, Object>> warnLinesInSubmitted() {
        return jdbc.queryForList("""
                SELECT l.cr_id AS "crId", l.line_no AS "lineNo", l.sku, c->>'code' AS code, c->>'message' AS message
                  FROM pricing.change_request_line l JOIN pricing.change_request r ON r.id = l.cr_id,
                       jsonb_array_elements(l.checks) c
                 WHERE r.status = 'SUBMITTED' AND c->>'result' = 'WARN'
                 ORDER BY l.cr_id DESC, l.line_no LIMIT 10""", Map.of());
    }
}
