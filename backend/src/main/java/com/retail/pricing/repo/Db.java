package com.retail.pricing.repo;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;

/** Small JDBC conversion helpers. pgJDBC does not bind java.time.Instant directly, so we go through Timestamp. */
public final class Db {
    private Db() {}

    public static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    public static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    public static BigDecimal dec(ResultSet rs, String col) throws SQLException {
        return rs.getBigDecimal(col);
    }

    public static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().scale() < 2 ? v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() : v.stripTrailingZeros().toPlainString();
    }
}
