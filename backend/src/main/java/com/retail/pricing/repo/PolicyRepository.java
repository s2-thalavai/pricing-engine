package com.retail.pricing.repo;

import com.retail.pricing.domain.guardrail.GuardrailTypes.GuardrailPolicy;
import com.retail.pricing.domain.guardrail.GuardrailTypes.PolicyType;
import com.retail.pricing.domain.guardrail.GuardrailTypes.ScopeType;
import com.retail.pricing.domain.workflow.ApprovalMatrix;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Guardrail policies (FR-032) and admin settings (FR-080). */
@Repository
public class PolicyRepository {

    private final NamedParameterJdbcTemplate jdbc;
    private final Json json;

    public PolicyRepository(NamedParameterJdbcTemplate jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<GuardrailPolicy> all() {
        return jdbc.query("SELECT * FROM pricing.guardrail_policy ORDER BY type, scope_type, scope_value, effective_from", (rs, i) ->
                new GuardrailPolicy(rs.getLong("id"), PolicyType.valueOf(rs.getString("type")), ScopeType.valueOf(rs.getString("scope_type")),
                        rs.getString("scope_value"), json.map(rs.getString("params")), rs.getString("mode"),
                        Db.instant(rs, "effective_from"), rs.getString("created_by")));
    }

    public long insert(GuardrailPolicy p) {
        Long id = jdbc.queryForObject("""
                INSERT INTO pricing.guardrail_policy (type, scope_type, scope_value, params, mode, effective_from, created_by)
                VALUES (:t, :st, :sv, CAST(:p AS jsonb), :m, :f, :by) RETURNING id""",
                new MapSqlParameterSource("t", p.type().name()).addValue("st", p.scopeType().name()).addValue("sv", p.scopeValue())
                        .addValue("p", json.write(p.params() == null ? Map.of() : p.params())).addValue("m", p.mode())
                        .addValue("f", Db.ts(p.effectiveFrom())).addValue("by", p.createdBy()), Long.class);
        return id == null ? 0 : id;
    }

    public Map<String, Object> setting(String key) {
        List<String> v = jdbc.queryForList("SELECT value::text FROM pricing.app_setting WHERE key = :k", Map.of("k", key), String.class);
        if (v.isEmpty()) return Map.of();
        Object tree = json.tree(v.get(0));
        if (tree instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked") Map<String, Object> mm = (Map<String, Object>) m;
            return mm;
        }
        return Map.of("value", tree);
    }

    public void putSetting(String key, Object value) {
        jdbc.update("""
                INSERT INTO pricing.app_setting (key, value) VALUES (:k, CAST(:v AS jsonb))
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value""",
                new MapSqlParameterSource("k", key).addValue("v", json.write(value)));
    }

    public ApprovalMatrix approvalMatrix() {
        Map<String, Object> m = setting("approval.matrix");
        ApprovalMatrix d = ApprovalMatrix.defaults();
        return new ApprovalMatrix(dec(m.get("autoMaxPct"), d.autoMaxPct()), num(m.get("autoMaxLines"), d.autoMaxLines()),
                dec(m.get("pmMaxPct"), d.pmMaxPct()), num(m.get("pmMaxLines"), d.pmMaxLines()));
    }

    public int slaHours() {
        Object v = setting("approval.slaHours").get("value");
        return num(v, 24);
    }

    private static BigDecimal dec(Object o, BigDecimal d) {
        return o == null ? d : new BigDecimal(o.toString());
    }

    private static int num(Object o, int d) {
        return o == null ? d : new BigDecimal(o.toString()).intValue();
    }
}
