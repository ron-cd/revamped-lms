package com.librarymanagement.database.repositories;

import com.librarymanagement.database.SqlText;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Read-only history queries over transactions, loan items and returns, plus the append-only correction log.
 * Nothing here deletes or rewrites borrowing history. Callers supply the connection.
 */
public class TransactionRepository {

    /** One loan item with its transaction, student, book, copy and return (if any). */
    public record HistoryRow(long itemId, long transactionId, String studentNo, String firstName, String middleName,
                             String lastName, long bookId, String bookTitle, long copyId, String copyCode,
                             String copyStatus, String issueDate, String dueDate, String itemStatus,
                             String returnDate, String returnCondition, String returnNotes,
                             String issuedBy, String returnedBy) {}

    public record CorrectionRow(long id, String action, String reason, String performedBy, String performedAt) {}

    /**
     * @param today        ISO date used to tell overdue from on-time loans
     * @param status       null (all) or ACTIVE (on loan, not overdue), OVERDUE, RETURNED, LOST, REVERSED
     * @param scopeUserId  null sees everything; otherwise only loans this user issued or took back
     * @param orderBy      one of the fixed clauses from {@link #ORDER_NEWEST} and friends (never user text)
     */
    public record Query(String search, String student, String book, String status, String fromDate, String toDate,
                        String today, Long scopeUserId, String orderBy) {}

    public static final String ORDER_NEWEST = "t.issue_date DESC, ti.id DESC";
    public static final String ORDER_OLDEST = "t.issue_date, ti.id";
    public static final String ORDER_DUE_EARLIEST = "ti.due_date, ti.id";
    public static final String ORDER_DUE_LATEST = "ti.due_date DESC, ti.id DESC";
    public static final String ORDER_STUDENT = "s.last_name COLLATE NOCASE, s.first_name COLLATE NOCASE, ti.id DESC";
    public static final String ORDER_BOOK = "b.title COLLATE NOCASE, ti.id DESC";
    public static final String ORDER_RETURNED_LATEST = "r.return_date DESC, ti.id DESC";

    private static final java.util.Set<String> ORDERS = java.util.Set.of(ORDER_NEWEST, ORDER_OLDEST,
            ORDER_DUE_EARLIEST, ORDER_DUE_LATEST, ORDER_STUDENT, ORDER_BOOK, ORDER_RETURNED_LATEST);

    private static final String SELECT = """
            SELECT ti.id, t.id, s.student_no, s.first_name, s.middle_name, s.last_name, b.id, b.title, bc.id,
                   bc.copy_code, bc.status, t.issue_date, ti.due_date, ti.status, r.return_date, r.condition,
                   r.notes, ui.full_name, ur.full_name""";

    private static final String FROM = """
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            JOIN users ui ON ui.id = t.issued_by
            LEFT JOIN returns r ON r.item_id = ti.id
            LEFT JOIN users ur ON ur.id = r.processed_by""";

    public List<HistoryRow> find(Connection c, Query q, int offset, int limit) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        String order = ORDERS.contains(q.orderBy()) ? q.orderBy() : ORDER_NEWEST;
        List<HistoryRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(SELECT + "\n" + FROM + where + " ORDER BY " + order
                + " LIMIT ? OFFSET ?")) {
            int i = bind(ps, params);
            ps.setInt(i++, limit);
            ps.setInt(i, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(map(rs));
            }
        }
        return rows;
    }

    public int count(Connection c, Query q) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*)\n" + FROM + where)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** One loan item. {@code scopeUserId} null means no restriction. */
    public Optional<HistoryRow> findOne(Connection c, long itemId, Long scopeUserId) throws SQLException {
        String sql = SELECT + "\n" + FROM + " WHERE ti.id = ?"
                + (scopeUserId == null ? "" : " AND (t.issued_by = ? OR r.processed_by = ?)");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, itemId);
            if (scopeUserId != null) {
                ps.setLong(2, scopeUserId);
                ps.setLong(3, scopeUserId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        }
    }

    public List<CorrectionRow> corrections(Connection c, long itemId) throws SQLException {
        List<CorrectionRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT tc.id, tc.action, tc.reason, u.full_name, tc.performed_at
                FROM transaction_corrections tc JOIN users u ON u.id = tc.performed_by
                WHERE tc.item_id = ? ORDER BY tc.id DESC""")) {
            ps.setLong(1, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new CorrectionRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5)));
                }
            }
        }
        return rows;
    }

    /** Appends to the correction log (the table refuses updates and deletes). */
    public long insertCorrection(Connection c, long itemId, String action, String reason, long performedBy,
                                 String beforeJson, String afterJson) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                INSERT INTO transaction_corrections(item_id, action, reason, performed_by, before_json, after_json)
                VALUES(?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, itemId);
            ps.setString(2, action);
            ps.setString(3, reason);
            ps.setLong(4, performedBy);
            ps.setString(5, beforeJson);
            ps.setString(6, afterJson);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    // ------------------------------------------------------------------ internals

    private static String where(Query q, List<Object> params) {
        StringBuilder w = new StringBuilder(" WHERE 1=1");

        if (q.scopeUserId() != null) {
            w.append(" AND (t.issued_by = ? OR r.processed_by = ?)");
            params.add(q.scopeUserId());
            params.add(q.scopeUserId());
        }
        if (q.status() != null) {
            switch (q.status()) {
                case "ACTIVE" -> { w.append(" AND ti.status = 'ACTIVE' AND ti.due_date >= ?"); params.add(q.today()); }
                case "OVERDUE" -> { w.append(" AND ti.status = 'ACTIVE' AND ti.due_date < ?"); params.add(q.today()); }
                case "RETURNED", "LOST", "REVERSED" -> { w.append(" AND ti.status = ?"); params.add(q.status()); }
                default -> throw new IllegalArgumentException("Unknown status filter: " + q.status());
            }
        }
        if (q.fromDate() != null) {
            w.append(" AND t.issue_date >= ?");
            params.add(q.fromDate());
        }
        if (q.toDate() != null) {
            w.append(" AND t.issue_date <= ?");
            params.add(q.toDate());
        }
        if (notBlank(q.student())) {
            String like = SqlText.likeContains(q.student());
            w.append(studentMatch());
            for (int i = 0; i < 3; i++) params.add(like);
        }
        if (notBlank(q.book())) {
            String like = SqlText.likeContains(q.book());
            w.append(bookMatch());
            for (int i = 0; i < 3; i++) params.add(like);
        }
        if (notBlank(q.search())) {
            String like = SqlText.likeContains(q.search());
            w.append(" AND (").append(studentMatch().substring(5)).append(" OR ").append(bookMatch().substring(5))
                    .append(" OR ui.full_name LIKE ? ESCAPE '\\' OR COALESCE(ur.full_name, '') LIKE ? ESCAPE '\\'");
            for (int i = 0; i < 6; i++) params.add(like);
            params.add(like);
            params.add(like);
            Long id = transactionNumber(q.search());
            if (id != null) {
                w.append(" OR t.id = ?");
                params.add(id);
            }
            w.append(")");
        }
        return w.toString();
    }

    /** " AND (...)" with three placeholders. */
    private static String studentMatch() {
        return " AND (s.student_no LIKE ? ESCAPE '\\'"
                + " OR (s.first_name || ' ' || s.last_name) LIKE ? ESCAPE '\\'"
                + " OR (s.last_name || ', ' || s.first_name) LIKE ? ESCAPE '\\')";
    }

    /** " AND (...)" with three placeholders. */
    private static String bookMatch() {
        return " AND (b.title LIKE ? ESCAPE '\\'"
                + " OR bc.copy_code LIKE ? ESCAPE '\\'"
                + " OR COALESCE(b.isbn, '') LIKE ? ESCAPE '\\')";
    }

    /** "T000123", "t-123" or "123" -> 123; anything else null. */
    static Long transactionNumber(String text) {
        String s = text.trim();
        if (s.length() > 1 && (s.charAt(0) == 'T' || s.charAt(0) == 't')) s = s.substring(1);
        if (s.startsWith("-")) s = s.substring(1);
        if (s.isEmpty() || s.length() > 12) return null;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i)) || s.charAt(i) > '9') return null;
        return Long.parseLong(s);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static int bind(PreparedStatement ps, List<Object> params) throws SQLException {
        int i = 1;
        for (Object p : params) ps.setObject(i++, p);
        return i;
    }

    private static HistoryRow map(ResultSet rs) throws SQLException {
        return new HistoryRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getString(10), rs.getString(11),
                rs.getString(12), rs.getString(13), rs.getString(14), rs.getString(15), rs.getString(16),
                rs.getString(17), rs.getString(18), rs.getString(19));
    }
}
