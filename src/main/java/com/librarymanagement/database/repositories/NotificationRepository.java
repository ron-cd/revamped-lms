package com.librarymanagement.database.repositories;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/** SQL for the notification centre. Callers supply the connection and decide which types a user may see. */
public class NotificationRepository {

    public record Row(long id, String type, String title, String message, String relatedType, Long relatedId,
                      boolean read, boolean archived, String createdAt) {}

    /** An open loan, as far as the due-date checks need to know. */
    public record LoanRef(long itemId, long studentId, String dueDate) {}

    public record TransactionSummary(String studentNo, String firstName, String middleName, String lastName, int items) {}

    public record ItemSummary(String bookTitle, String studentNo, String firstName, String middleName, String lastName) {}

    private static final String COLUMNS =
            "id, type, title, message, related_type, related_id, is_read, is_archived, created_at";

    // ------------------------------------------------------------------ creating and updating

    /** Adds a notification unless one with the same key exists. Returns true when a row was added. */
    public boolean insertIfAbsent(Connection c, String type, String title, String message, String relatedType,
                                  Long relatedId, String dedupeKey, String createdAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT OR IGNORE INTO notifications(type, title, message, related_type, related_id, dedupe_key, created_at)
                VALUES(?,?,?,?,?,?,?)""")) {
            ps.setString(1, type);
            ps.setString(2, title);
            ps.setString(3, message);
            ps.setString(4, relatedType);
            if (relatedId == null) ps.setNull(5, java.sql.Types.INTEGER); else ps.setLong(5, relatedId);
            ps.setString(6, dedupeKey);
            ps.setString(7, createdAt);
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Keeps one summary notification (overdue, due soon) up to date. It is created when missing and raised again
     * (unread, not archived) only when {@code stateKey} differs from what it last described.
     * Returns true when something was created or changed.
     */
    public boolean upsertDigest(Connection c, String type, String dedupeKey, String title, String message,
                                String stateKey, String nowUtc) throws SQLException {
        String existing = null;
        boolean found = false;
        try (PreparedStatement ps = c.prepareStatement("SELECT state_key FROM notifications WHERE dedupe_key = ?")) {
            ps.setString(1, dedupeKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) { found = true; existing = rs.getString(1); }
            }
        }
        if (!found) {
            try (PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO notifications(type, title, message, dedupe_key, state_key, created_at)
                    VALUES(?,?,?,?,?,?)""")) {
                ps.setString(1, type);
                ps.setString(2, title);
                ps.setString(3, message);
                ps.setString(4, dedupeKey);
                ps.setString(5, stateKey);
                ps.setString(6, nowUtc);
                ps.executeUpdate();
            }
            return true;
        }
        if (stateKey.equals(existing)) return false;
        try (PreparedStatement ps = c.prepareStatement("""
                UPDATE notifications SET title = ?, message = ?, state_key = ?, is_read = 0, is_archived = 0,
                       created_at = ? WHERE dedupe_key = ?""")) {
            ps.setString(1, title);
            ps.setString(2, message);
            ps.setString(3, stateKey);
            ps.setString(4, nowUtc);
            ps.setString(5, dedupeKey);
            ps.executeUpdate();
        }
        return true;
    }

    /** The situation a summary described has passed: archive it and forget its state. Returns true if it changed. */
    public boolean resolveDigest(Connection c, String dedupeKey) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                UPDATE notifications SET is_archived = 1, is_read = 1, state_key = NULL
                WHERE dedupe_key = ? AND (is_archived = 0 OR state_key IS NOT NULL)""")) {
            ps.setString(1, dedupeKey);
            return ps.executeUpdate() > 0;
        }
    }

    public boolean setRead(Connection c, long id, boolean read) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE notifications SET is_read = ? WHERE id = ?")) {
            ps.setInt(1, read ? 1 : 0);
            ps.setLong(2, id);
            return ps.executeUpdate() == 1;
        }
    }

    /** Archiving also marks the notification read. Restoring keeps its read state. */
    public boolean setArchived(Connection c, long id, boolean archived) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(archived
                ? "UPDATE notifications SET is_archived = 1, is_read = 1 WHERE id = ?"
                : "UPDATE notifications SET is_archived = 0 WHERE id = ?")) {
            ps.setLong(1, id);
            return ps.executeUpdate() == 1;
        }
    }

    public int markAllRead(Connection c, List<String> types) throws SQLException {
        if (types.isEmpty()) return 0;
        try (PreparedStatement ps = c.prepareStatement("UPDATE notifications SET is_read = 1 WHERE is_read = 0 "
                + "AND is_archived = 0 AND type IN (" + marks(types.size()) + ")")) {
            bindStrings(ps, 1, types);
            return ps.executeUpdate();
        }
    }

    public int archiveRead(Connection c, List<String> types) throws SQLException {
        if (types.isEmpty()) return 0;
        try (PreparedStatement ps = c.prepareStatement("UPDATE notifications SET is_archived = 1 WHERE is_read = 1 "
                + "AND is_archived = 0 AND type IN (" + marks(types.size()) + ")")) {
            bindStrings(ps, 1, types);
            return ps.executeUpdate();
        }
    }

    // ------------------------------------------------------------------ reading

    public Optional<Row> findById(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM notifications WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        }
    }

    /** {@code view}: "UNREAD", "ALL" (everything not archived) or "ARCHIVED". Newest first. */
    public List<Row> find(Connection c, List<String> types, String view, int offset, int limit) throws SQLException {
        if (types.isEmpty()) return List.of();
        List<Row> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT " + COLUMNS + " FROM notifications WHERE "
                + viewClause(view) + " AND type IN (" + marks(types.size()) + ")"
                + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?")) {
            int i = bindStrings(ps, 1, types);
            ps.setInt(i++, limit);
            ps.setInt(i, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(map(rs));
            }
        }
        return rows;
    }

    public int count(Connection c, List<String> types, String view) throws SQLException {
        if (types.isEmpty()) return 0;
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM notifications WHERE "
                + viewClause(view) + " AND type IN (" + marks(types.size()) + ")")) {
            bindStrings(ps, 1, types);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    // ------------------------------------------------------------------ what the checks look at

    /** Open loans due before {@code beforeIso} (overdue when that is today). */
    public List<LoanRef> openLoansDueBefore(Connection c, String beforeIso) throws SQLException {
        return loans(c, "ti.due_date < ?", beforeIso);
    }

    /** Open loans due from {@code fromIso} up to and including {@code lastDayIso}. */
    public List<LoanRef> openLoansDueBetween(Connection c, String fromIso, String lastDayIso) throws SQLException {
        return loans(c, "ti.due_date >= ? AND ti.due_date <= ?", fromIso, lastDayIso);
    }

    private static List<LoanRef> loans(Connection c, String condition, String... params) throws SQLException {
        List<LoanRef> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT ti.id, t.student_id, ti.due_date
                FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id
                WHERE ti.status = 'ACTIVE'""" + " AND " + condition + " ORDER BY ti.id")) {
            for (int i = 0; i < params.length; i++) ps.setString(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(new LoanRef(rs.getLong(1), rs.getLong(2), rs.getString(3)));
            }
        }
        return rows;
    }

    public Optional<TransactionSummary> transactionSummary(Connection c, long transactionId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT s.student_no, s.first_name, s.middle_name, s.last_name, COUNT(ti.id)
                FROM transactions t JOIN students s ON s.id = t.student_id
                JOIN transaction_items ti ON ti.transaction_id = t.id
                WHERE t.id = ? GROUP BY t.id""")) {
            ps.setLong(1, transactionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new TransactionSummary(rs.getString(1), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getInt(5))) : Optional.empty();
            }
        }
    }

    public Optional<ItemSummary> itemSummary(Connection c, long itemId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT b.title, s.student_no, s.first_name, s.middle_name, s.last_name
                FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id
                JOIN students s ON s.id = t.student_id
                JOIN book_copies bc ON bc.id = ti.copy_id JOIN books b ON b.id = bc.book_id
                WHERE ti.id = ?""")) {
            ps.setLong(1, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(new ItemSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5))) : Optional.empty();
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String viewClause(String view) {
        return switch (view) {
            case "UNREAD" -> "is_archived = 0 AND is_read = 0";
            case "ARCHIVED" -> "is_archived = 1";
            default -> "is_archived = 0";
        };
    }

    private static String marks(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    private static int bindStrings(PreparedStatement ps, int start, List<String> values) throws SQLException {
        int i = start;
        for (String v : values) ps.setString(i++, v);
        return i;
    }

    private static Row map(ResultSet rs) throws SQLException {
        long related = rs.getLong(6);
        Long relatedId = rs.wasNull() ? null : related;
        return new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), relatedId,
                rs.getInt(7) == 1, rs.getInt(8) == 1, rs.getString(9));
    }
}
