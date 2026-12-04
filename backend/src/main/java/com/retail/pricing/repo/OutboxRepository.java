package com.retail.pricing.repo;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Transactional outbox (ADR-003, FR-061). The id doubles as the delta-feed sequence (FR-057). */
@Repository
public class OutboxRepository {

    public record OutboxRow(long id, UUID eventId, String eventType, String aggregateKey, String zone, Object payload,
                            Instant createdAt, Instant publishedAt, int attempts, String lastError) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Json json;

    public OutboxRepository(NamedParameterJdbcTemplate jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private OutboxRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new OutboxRow(rs.getLong("id"), UUID.fromString(rs.getString("event_id")), rs.getString("event_type"),
                rs.getString("aggregate_key"), rs.getString("zone_code"), json.tree(rs.getString("payload")),
                Db.instant(rs, "created_at"), Db.instant(rs, "published_at"), rs.getInt("attempts"), rs.getString("last_error"));
    }

    public void insert(String eventType, String key, String zone, Object payload) {
        jdbc.update("""
                INSERT INTO pricing.outbox (event_type, aggregate_key, zone_code, payload) VALUES (:t, :k, :z, CAST(:p AS jsonb))""",
                new MapSqlParameterSource("t", eventType).addValue("k", key).addValue("z", zone).addValue("p", json.write(payload)));
    }

    public List<OutboxRow> lockUnpublished(int limit) {
        return jdbc.query("""
                SELECT * FROM pricing.outbox WHERE published_at IS NULL AND attempts < 20
                 ORDER BY id LIMIT :lim FOR UPDATE SKIP LOCKED""", Map.of("lim", limit), (rs, i) -> row(rs));
    }

    public void markPublished(long id) {
        jdbc.update("UPDATE pricing.outbox SET published_at = now(), attempts = attempts + 1, last_error = NULL WHERE id = :id", Map.of("id", id));
    }

    public void markFailed(long id, String error) {
        jdbc.update("UPDATE pricing.outbox SET attempts = attempts + 1, last_error = :e WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("e", error == null ? "error" : error.substring(0, Math.min(error.length(), 1000))));
    }

    public void replay(long id) {
        jdbc.update("UPDATE pricing.outbox SET published_at = NULL, attempts = 0, last_error = NULL WHERE id = :id", Map.of("id", id));
    }

    /** Delta feed: price-changed events for the zone (national lists of the zone's country included) after the cursor. */
    public List<OutboxRow> priceChanges(String zone, String country, long after, int limit) {
        return jdbc.query("""
                SELECT * FROM pricing.outbox
                 WHERE event_type = 'pricing.price-changed.v1' AND id > :after
                   AND (zone_code = :z OR (zone_code IS NULL AND payload->>'country' = :c))
                 ORDER BY id LIMIT :lim""",
                new MapSqlParameterSource("z", zone).addValue("c", country).addValue("after", after).addValue("lim", limit), (rs, i) -> row(rs));
    }

    public List<OutboxRow> recent(String filter, int limit) {
        String where = switch (filter == null ? "" : filter) {
            case "pending" -> "WHERE published_at IS NULL";
            case "failed" -> "WHERE published_at IS NULL AND last_error IS NOT NULL";
            default -> "";
        };
        return jdbc.query("SELECT * FROM pricing.outbox " + where + " ORDER BY id DESC LIMIT :lim", Map.of("lim", limit), (rs, i) -> row(rs));
    }

    public Map<String, Object> stats() {
        return jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE published_at IS NULL) AS pending,
                       count(*) FILTER (WHERE published_at IS NULL AND last_error IS NOT NULL) AS failing,
                       coalesce(extract(epoch FROM now() - min(created_at) FILTER (WHERE published_at IS NULL)), 0)::int AS "oldestPendingSeconds"
                  FROM pricing.outbox""", Map.of());
    }
}
