package com.librarymanagement.database.repositories;

import com.librarymanagement.database.SqlText;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/** The audit log. Entries are only ever added; the database refuses to change or delete them. */
public class AuditRepository {

    /** ORDER BY clauses the caller may choose from (never built from user text). */
    public static final String ORDER_NEWEST = "a.id DESC";
    public static final String ORDER_OLDEST = "a.id ASC";
    public static final String ORDER_USER = "COALESCE(u.full_name, '') COLLATE NOCASE, a.id DESC";
    public static final String ORDER_ACTION = "a.action, a.id DESC";

    /**
     * Search criteria. Every field except {@code orderBy} is optional (null or empty means no restriction).
     * {@code labelCodes} are action codes whose readable name matched the search text.
     * {@code actionPrefixes} restrict to actions starting with any of them. The time bounds are stored-format UTC
     * timestamps: {@code fromUtc} inclusive, {@code toUtc} exclusive.
     */
    public record Query(String search, String user, List<String> labelCodes, List<String> actionPrefixes,
                        String fromUtc, String toUtc, String orderBy) {}

    public record AuditRow(long id, String createdAt, String userName, String username, String action,
                           String entityType, String entityId, String details, String oldValue, String newValue) {}

    private static final String SELECT = """
            SELECT a.id, a.created_at, u.full_name, u.username, a.action, a.entity_type, a.entity_id, a.details,
                   a.old_value, a.new_value
            FROM audit_logs a LEFT JOIN users u ON u.id = a.user_id""";

    /** Appends one entry. Callers must never pass passwords or other secrets in any field. */
    public void append(Connection c, Long userId, String action, String entityType, String entityId,
                       String details) throws SQLException {
        append(c, userId, action, entityType, entityId, details, null, null);
    }

    /** Same, with the previous and new values of what changed (never credentials). */
    public void append(Connection c, Long userId, String action, String entityType, String entityId,
                       String details, String oldValue, String newValue) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO audit_logs(user_id, action, entity_type, entity_id, details, old_value, new_value) "
                        + "VALUES(?,?,?,?,?,?,?)")) {
            if (userId == null) ps.setNull(1, Types.INTEGER); else ps.setLong(1, userId);
            ps.setString(2, action);
            ps.setString(3, entityType);
            ps.setString(4, entityId);
            ps.setString(5, details);
            ps.setString(6, oldValue);
            ps.setString(7, newValue);
            ps.executeUpdate();
        }
    }

    public List<AuditRow> find(Connection c, Query q, int offset, int limit) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        List<AuditRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT + where + " ORDER BY " + q.orderBy() + " LIMIT ? OFFSET ?")) {
            int i = bind(ps, params);
            ps.setInt(i++, limit);
            ps.setInt(i, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new AuditRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                            rs.getString(10)));
                }
            }
        }
        return rows;
    }

    public int count(Connection c, Query q) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT COUNT(*) FROM audit_logs a LEFT JOIN users u ON u.id = a.user_id" + where)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** The highest entry number so far (0 when the log is empty). */
    public long maxId(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT COALESCE(MAX(id), 0) FROM audit_logs");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /**
     * Entries with a number above {@code afterId} up to {@code upToId} for the given actions, recorded at or after
     * {@code sinceUtc}. At most {@code limit} of the newest ones, returned oldest first.
     */
    public List<AuditRow> eventsBetween(Connection c, long afterId, long upToId, List<String> actions, String sinceUtc,
                                        int limit) throws SQLException {
        if (actions.isEmpty()) return List.of();
        String in = String.join(",", java.util.Collections.nCopies(actions.size(), "?"));
        List<AuditRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT + " WHERE a.id > ? AND a.id <= ? AND a.created_at >= ?"
                + " AND a.action IN (" + in + ") ORDER BY a.id DESC LIMIT ?")) {
            int i = 1;
            ps.setLong(i++, afterId);
            ps.setLong(i++, upToId);
            ps.setString(i++, sinceUtc);
            for (String a : actions) ps.setString(i++, a);
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new AuditRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                            rs.getString(10)));
                }
            }
        }
        java.util.Collections.reverse(rows);
        return rows;
    }

    private static String where(Query q, List<Object> params) {
        List<String> clauses = new ArrayList<>();
        if (q.search() != null && !q.search().isBlank()) {
            String like = SqlText.likeContains(q.search());
            StringBuilder s = new StringBuilder("(");
            String[] columns = {"a.action", "a.entity_type", "a.entity_id", "a.details", "a.old_value", "a.new_value",
                    "u.full_name", "u.username"};
            for (int i = 0; i < columns.length; i++) {
                if (i > 0) s.append(" OR ");
                s.append(columns[i]).append(" LIKE ? ESCAPE '\\'");
                params.add(like);
            }
            if (q.labelCodes() != null && !q.labelCodes().isEmpty()) {
                s.append(" OR a.action IN (").append(String.join(",", java.util.Collections.nCopies(q.labelCodes().size(), "?")))
                        .append(")");
                params.addAll(q.labelCodes());
            }
            clauses.add(s.append(")").toString());
        }
        if (q.user() != null && !q.user().isBlank()) {
            String like = SqlText.likeContains(q.user());
            clauses.add("(u.full_name LIKE ? ESCAPE '\\' OR u.username LIKE ? ESCAPE '\\')");
            params.add(like);
            params.add(like);
        }
        if (q.actionPrefixes() != null && !q.actionPrefixes().isEmpty()) {
            StringBuilder s = new StringBuilder("(");
            for (int i = 0; i < q.actionPrefixes().size(); i++) {
                if (i > 0) s.append(" OR ");
                s.append("a.action LIKE ? ESCAPE '\\'");
                params.add(SqlText.likePrefix(q.actionPrefixes().get(i)));
            }
            clauses.add(s.append(")").toString());
        }
        if (q.fromUtc() != null) {
            clauses.add("a.created_at >= ?");
            params.add(q.fromUtc());
        }
        if (q.toUtc() != null) {
            clauses.add("a.created_at < ?");
            params.add(q.toUtc());
        }
        return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
    }

    private static int bind(PreparedStatement ps, List<Object> params) throws SQLException {
        int i = 1;
        for (Object p : params) ps.setObject(i++, p);
        return i;
    }
}
