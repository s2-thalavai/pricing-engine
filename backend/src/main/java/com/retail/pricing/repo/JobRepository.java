package com.retail.pricing.repo;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Simulation runs (FR-040…FR-044), bulk-upload jobs (FR-018) and idempotency keys (E-07/E-08). */
@Repository
public class JobRepository {

    public record SimulationRow(String id, String name, String crId, Object scenario, String status, BigDecimal progressPct,
                                Object summary, Object cells, Object inputs, String error, String createdBy, Instant createdAt, Instant completedAt) {}

    public record UploadRow(String id, String crId, String fileName, String status, int total, int processed, int pass, int warn,
                            int block, String message, String createdBy, Instant createdAt, Instant completedAt, boolean hasErrors) {}

    public record IdemRow(String key, String requestHash, Integer status, String body) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Json json;

    public JobRepository(NamedParameterJdbcTemplate jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ---------------------------------------------------------------- simulations

    public String nextSimulationId() {
        return "SIM-" + jdbc.queryForObject("SELECT nextval('pricing.simulation_seq')", Map.of(), Long.class);
    }

    public void insertSimulation(String id, String name, String crId, Object scenario, String createdBy) {
        jdbc.update("""
                INSERT INTO pricing.simulation_run (id, name, cr_id, scenario, status, created_by)
                VALUES (:id, :n, :cr, CAST(:s AS jsonb), 'QUEUED', :by)""",
                new MapSqlParameterSource("id", id).addValue("n", name).addValue("cr", crId).addValue("s", json.write(scenario)).addValue("by", createdBy));
    }

    public void simulationProgress(String id, String status, BigDecimal pct) {
        jdbc.update("UPDATE pricing.simulation_run SET status = :st, progress_pct = :p WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("st", status).addValue("p", pct));
    }

    public void completeSimulation(String id, Object summary, Object cells, Object inputs) {
        jdbc.update("""
                UPDATE pricing.simulation_run SET status = 'COMPLETED', progress_pct = 100, summary = CAST(:s AS jsonb),
                       cells = CAST(:c AS jsonb), inputs = CAST(:i AS jsonb), completed_at = now() WHERE id = :id""",
                new MapSqlParameterSource("id", id).addValue("s", json.write(summary)).addValue("c", json.write(cells)).addValue("i", json.write(inputs)));
    }

    public void failSimulation(String id, String error) {
        jdbc.update("UPDATE pricing.simulation_run SET status = 'FAILED', error = :e, completed_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("e", error));
    }

    public Optional<SimulationRow> simulation(String id, boolean withCells) {
        return jdbc.query("SELECT * FROM pricing.simulation_run WHERE id = :id", Map.of("id", id), (rs, i) -> sim(rs, withCells)).stream().findFirst();
    }

    public List<SimulationRow> simulations(int limit) {
        return jdbc.query("SELECT * FROM pricing.simulation_run ORDER BY created_at DESC LIMIT :l", Map.of("l", limit), (rs, i) -> sim(rs, false));
    }

    public void linkSimulationToCr(String crId, String simId) {
        jdbc.update("UPDATE pricing.change_request SET simulation_id = :s WHERE id = :cr", Map.of("s", simId, "cr", crId));
    }

    private SimulationRow sim(java.sql.ResultSet rs, boolean withCells) throws java.sql.SQLException {
        return new SimulationRow(rs.getString("id"), rs.getString("name"), rs.getString("cr_id"), json.tree(rs.getString("scenario")),
                rs.getString("status"), rs.getBigDecimal("progress_pct"), json.tree(rs.getString("summary")),
                withCells ? json.tree(rs.getString("cells")) : null, withCells ? json.tree(rs.getString("inputs")) : null,
                rs.getString("error"), rs.getString("created_by"), Db.instant(rs, "created_at"), Db.instant(rs, "completed_at"));
    }

    // ---------------------------------------------------------------- uploads

    public String nextUploadId() {
        return "UPL-" + jdbc.queryForObject("SELECT nextval('pricing.upload_seq')", Map.of(), Long.class);
    }

    public void insertUpload(String id, String crId, String fileName, int total, String createdBy) {
        jdbc.update("""
                INSERT INTO pricing.upload_job (id, cr_id, file_name, status, total, created_by) VALUES (:id, :cr, :f, 'QUEUED', :t, :by)""",
                new MapSqlParameterSource("id", id).addValue("cr", crId).addValue("f", fileName).addValue("t", total).addValue("by", createdBy));
    }

    public void uploadProgress(String id, String status, int processed, int pass, int warn, int block) {
        jdbc.update("""
                UPDATE pricing.upload_job SET status = :st, processed = :p, pass_count = :ok, warn_count = :w, block_count = :b WHERE id = :id""",
                new MapSqlParameterSource("id", id).addValue("st", status).addValue("p", processed).addValue("ok", pass).addValue("w", warn).addValue("b", block));
    }

    public void finishUpload(String id, String status, String message, String errorCsv) {
        jdbc.update("UPDATE pricing.upload_job SET status = :st, message = :m, error_csv = :e, completed_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("st", status).addValue("m", message).addValue("e", errorCsv));
    }

    public Optional<UploadRow> upload(String id) {
        return jdbc.query("SELECT *, error_csv IS NOT NULL AS has_errors FROM pricing.upload_job WHERE id = :id", Map.of("id", id), (rs, i) ->
                new UploadRow(rs.getString("id"), rs.getString("cr_id"), rs.getString("file_name"), rs.getString("status"), rs.getInt("total"),
                        rs.getInt("processed"), rs.getInt("pass_count"), rs.getInt("warn_count"), rs.getInt("block_count"), rs.getString("message"),
                        rs.getString("created_by"), Db.instant(rs, "created_at"), Db.instant(rs, "completed_at"), rs.getBoolean("has_errors")))
                .stream().findFirst();
    }

    public Optional<String> uploadErrors(String id) {
        return jdbc.queryForList("SELECT error_csv FROM pricing.upload_job WHERE id = :id", Map.of("id", id), String.class).stream()
                .filter(java.util.Objects::nonNull).findFirst();
    }

    // ---------------------------------------------------------------- idempotency

    /** True when this call claimed the key; false when it already existed. */
    public boolean claimKey(String key, String hash) {
        return jdbc.update("INSERT INTO pricing.idempotency_key (idem_key, request_hash) VALUES (:k, :h) ON CONFLICT (idem_key) DO NOTHING",
                Map.of("k", key, "h", hash)) == 1;
    }

    public Optional<IdemRow> key(String key) {
        return jdbc.query("SELECT * FROM pricing.idempotency_key WHERE idem_key = :k", Map.of("k", key), (rs, i) ->
                new IdemRow(rs.getString("idem_key"), rs.getString("request_hash"), (Integer) rs.getObject("response_status"),
                        rs.getString("response_body"))).stream().findFirst();
    }

    public void storeResponse(String key, int status, String body) {
        jdbc.update("UPDATE pricing.idempotency_key SET response_status = :s, response_body = :b WHERE idem_key = :k",
                new MapSqlParameterSource("k", key).addValue("s", status).addValue("b", body));
    }

    public void releaseKey(String key) {
        jdbc.update("DELETE FROM pricing.idempotency_key WHERE idem_key = :k", Map.of("k", key));
    }

    public int purgeKeys(Instant before) {
        return jdbc.update("DELETE FROM pricing.idempotency_key WHERE created_at < :t", new MapSqlParameterSource("t", Db.ts(before)));
    }
}
