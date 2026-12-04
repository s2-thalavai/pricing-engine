package com.retail.pricing.repo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** jsonb / array helpers for the JDBC repositories. */
@Component
public class Json {

    private final ObjectMapper mapper;

    public Json(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String write(Object o) {
        if (o == null) return null;
        try {
            return mapper.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public <T> T read(String s, TypeReference<T> type) {
        if (s == null) return null;
        try {
            return mapper.readValue(s, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public Map<String, Object> map(String s) {
        return read(s, new TypeReference<Map<String, Object>>() {});
    }

    /** Parses jsonb into a generic tree (Map/List) so it can be returned in API responses unchanged. */
    public Object tree(String s) {
        return read(s, new TypeReference<Object>() {});
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public static List<String> stringArray(ResultSet rs, String col) throws SQLException {
        Array a = rs.getArray(col);
        if (a == null) return List.of();
        return Arrays.asList((String[]) a.getArray());
    }
}
