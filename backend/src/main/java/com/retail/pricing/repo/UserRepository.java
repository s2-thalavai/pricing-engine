package com.retail.pricing.repo;

import com.retail.pricing.security.CurrentUser;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class UserRepository {

    private final NamedParameterJdbcTemplate jdbc;

    private static final RowMapper<CurrentUser> MAPPER = (rs, i) -> new CurrentUser(
            rs.getString("username"), rs.getString("display_name"), rs.getString("title"),
            new HashSet<>(Json.stringArray(rs, "roles")), new HashSet<>(Json.stringArray(rs, "approver_groups")),
            Json.stringArray(rs, "country_scope"), Json.stringArray(rs, "category_scope"));

    public UserRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CurrentUser> find(String username) {
        return jdbc.query("SELECT * FROM pricing.app_user WHERE username = :u", Map.of("u", username), MAPPER).stream().findFirst();
    }

    public List<Map<String, Object>> listWithLogin() {
        return jdbc.query("SELECT * FROM pricing.app_user ORDER BY username", Map.of(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("username", rs.getString("username"));
            m.put("displayName", rs.getString("display_name"));
            m.put("title", rs.getString("title"));
            m.put("roles", Json.stringArray(rs, "roles"));
            m.put("approverGroups", Json.stringArray(rs, "approver_groups"));
            m.put("countryScope", Json.stringArray(rs, "country_scope"));
            m.put("categoryScope", Json.stringArray(rs, "category_scope"));
            Timestamp t = rs.getTimestamp("last_login");
            if (t != null) m.put("lastLogin", t.toInstant());
            return m;
        });
    }

    public void touchLogin(String username, Instant at) {
        jdbc.update("UPDATE pricing.app_user SET last_login = :t WHERE username = :u", Map.of("t", Timestamp.from(at), "u", username));
    }
}
