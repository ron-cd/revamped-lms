package com.librarymanagement.database.repositories;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class SettingsRepository {

    public String get(Connection c, String key, String defaultValue) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT value FROM system_settings WHERE key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : defaultValue;
            }
        }
    }

    /** Reads an integer setting; a missing or unparsable value falls back to the default. */
    public int getInt(Connection c, String key, int defaultValue) throws SQLException {
        String raw = get(c, key, null);
        if (raw == null) return defaultValue;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** Every stored setting. */
    public java.util.Map<String, String> all(Connection c) throws SQLException {
        java.util.Map<String, String> values = new java.util.HashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT key, value FROM system_settings");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) values.put(rs.getString(1), rs.getString(2));
        }
        return values;
    }

    /** Creates or changes a setting and records who changed it. */
    public void set(Connection c, String key, String value, long userId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO system_settings(key, value, updated_by, updated_at)
                VALUES(?, ?, ?, strftime('%Y-%m-%dT%H:%M:%SZ', 'now'))
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_by = excluded.updated_by,
                                               updated_at = excluded.updated_at""")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.setLong(3, userId);
            ps.executeUpdate();
        }
    }
}
