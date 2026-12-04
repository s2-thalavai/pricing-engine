package com.retail.pricing.repo;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Append-only audit log (FR-070). The hash chain is computed by the trg_audit_chain trigger. */
@Repository
public class AuditRepository {

    public record AuditRow(long id, Instant at, String actor, String action, String entityType, String entityId, String crId,
                           String summary, Object before, Object after, String clientIp, String requestId, String hash) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Json json;

    public AuditRepository(NamedParameterJdbcTemplate jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void insert(String actor, String action, String entityType, String entityId, String crId, String summary,
                       Object before, Object after, String clientIp, String requestId) {
        jdbc.update("""
                INSERT INTO pricing.audit_log (actor, action, entity_type, entity_id, cr_id, summary, before, after, client_ip, request_id)
                VALUES (:a, :ac, :et, :ei, :cr, :s, CAST(:b AS jsonb), CAST(:af AS jsonb), :ip, :rid)""",
                new MapSqlParameterSource("a", actor).addValue("ac", action).addValue("et", entityType).addValue("ei", entityId)
                        .addValue("cr", crId).addValue("s", summary).addValue("b", json.write(before)).addValue("af", json.write(after))
                        .addValue("ip", clientIp).addValue("rid", requestId));
    }

    public List<AuditRow> search(String entityType, String entityId, String actor, String action, String crId, Instant since, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM pricing.audit_log WHERE at >= :since");
        MapSqlParameterSource p = new MapSqlParameterSource("since", Db.ts(since));
        if (entityType != null && !entityType.isBlank()) { sql.append(" AND entity_type = :et"); p.addValue("et", entityType); }
        if (entityId != null && !entityId.isBlank()) { sql.append(" AND entity_id = :ei"); p.addValue("ei", entityId); }
        if (actor != null && !actor.isBlank()) { sql.append(" AND actor = :a"); p.addValue("a", actor); }
        if (action != null && !action.isBlank()) { sql.append(" AND action = :ac"); p.addValue("ac", action); }
        if (crId != null && !crId.isBlank()) { sql.append(" AND (cr_id = :cr OR entity_id = :cr)"); p.addValue("cr", crId); }
        sql.append(" ORDER BY id DESC LIMIT :lim");
        p.addValue("lim", Math.min(limit, 2000));
        return jdbc.query(sql.toString(), p, (rs, i) -> new AuditRow(rs.getLong("id"), Db.instant(rs, "at"), rs.getString("actor"),
                rs.getString("action"), rs.getString("entity_type"), rs.getString("entity_id"), rs.getString("cr_id"), rs.getString("summary"),
                json.tree(rs.getString("before")), json.tree(rs.getString("after")), rs.getString("client_ip"), rs.getString("request_id"),
                rs.getString("hash")));
    }

    /** Null when the whole chain verifies, else the first broken row id. */
    public Long verifyChain() {
        return jdbc.queryForObject("SELECT pricing.fn_verify_audit_chain()", Map.of(), Long.class);
    }

    public List<Map<String, Object>> countsByHour(String action, Instant since) {
        return jdbc.queryForList("""
                SELECT date_trunc('hour', at AT TIME ZONE 'UTC') AT TIME ZONE 'UTC' AS hour, count(*) AS n FROM pricing.audit_log
                 WHERE action = :a AND at >= :since GROUP BY 1 ORDER BY 1""",
                new MapSqlParameterSource("a", action).addValue("since", Db.ts(since)));
    }

    public int count(String action, Instant since) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM pricing.audit_log WHERE action = :a AND at >= :since",
                new MapSqlParameterSource("a", action).addValue("since", Db.ts(since)), Integer.class);
        return n == null ? 0 : n;
    }
}
