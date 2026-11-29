package com.librarymanagement.database.repositories;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Read-only queries behind the dashboard. Everything is counted from the database; nothing is stored or cached. */
public class DashboardRepository {

    public record Counts(int totalBooks, int availableCopies, int students, int issued, int overdue, int damaged) {}

    /** A loan with its student and book. {@code extra} is the return date or null. */
    public record LoanRow(String studentNo, String firstName, String middleName, String lastName, String bookTitle,
                          String copyCode, String issueDate, String dueDate, String extra) {}

    public record ActivityRow(String createdAt, String userName, String action, String details) {}

    public record OverdueTotals(int loans, int students, String oldestDue) {}

    private static final String LOAN_COLUMNS = """
            SELECT s.student_no, s.first_name, s.middle_name, s.last_name, b.title, bc.copy_code,
                   t.issue_date, ti.due_date""";

    private static final String LOAN_FROM = """
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id""";

    /** Books and copies of archived books are not counted as available; damaged counts every damaged copy. */
    public Counts counts(Connection c, String todayIso) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT
                  (SELECT COUNT(*) FROM books WHERE is_archived = 0),
                  (SELECT COUNT(*) FROM book_copies bc JOIN books b ON b.id = bc.book_id
                    WHERE bc.status = 'AVAILABLE' AND b.is_archived = 0),
                  (SELECT COUNT(*) FROM students),
                  (SELECT COUNT(*) FROM transaction_items WHERE status = 'ACTIVE'),
                  (SELECT COUNT(*) FROM transaction_items WHERE status = 'ACTIVE' AND due_date < ?),
                  (SELECT COUNT(*) FROM book_copies WHERE status = 'DAMAGED')""")) {
            ps.setString(1, todayIso);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Counts(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6));
            }
        }
    }

    /** Newest issued loans (reversed ones left out). {@code issuedBy} null means everyone's. */
    public List<LoanRow> recentIssues(Connection c, Long issuedBy, int limit) throws SQLException {
        String sql = LOAN_COLUMNS + ", NULL\n" + LOAN_FROM + " WHERE ti.status <> 'REVERSED'"
                + (issuedBy == null ? "" : " AND t.issued_by = ?")
                + " ORDER BY t.issue_date DESC, ti.id DESC LIMIT ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (issuedBy != null) ps.setLong(i++, issuedBy);
            ps.setInt(i, limit);
            return rows(ps);
        }
    }

    /** Newest returns, including lost books (reversed loans left out). {@code processedBy} null means everyone's. */
    public List<LoanRow> recentReturns(Connection c, Long processedBy, int limit) throws SQLException {
        String sql = LOAN_COLUMNS + ", r.condition || '|' || r.return_date\n" + LOAN_FROM
                + " JOIN returns r ON r.item_id = ti.id WHERE ti.status IN ('RETURNED', 'LOST')"
                + (processedBy == null ? "" : " AND r.processed_by = ?")
                + " ORDER BY r.return_date DESC, r.id DESC LIMIT ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (processedBy != null) ps.setLong(i++, processedBy);
            ps.setInt(i, limit);
            return rows(ps);
        }
    }

    /** Open loans past their due date, longest overdue first. */
    public List<LoanRow> overdue(Connection c, String todayIso, int limit) throws SQLException {
        String sql = LOAN_COLUMNS + ", NULL\n" + LOAN_FROM
                + " WHERE ti.status = 'ACTIVE' AND ti.due_date < ? ORDER BY ti.due_date, ti.id LIMIT ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, todayIso);
            ps.setInt(2, limit);
            return rows(ps);
        }
    }

    public OverdueTotals overdueTotals(Connection c, String todayIso) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT COUNT(*), COUNT(DISTINCT t.student_id), MIN(ti.due_date)
                FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id
                WHERE ti.status = 'ACTIVE' AND ti.due_date < ?""")) {
            ps.setString(1, todayIso);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new OverdueTotals(rs.getInt(1), rs.getInt(2), rs.getString(3));
            }
        }
    }

    /** Open loans due from today up to and including {@code lastDayIso}, soonest first. */
    public List<LoanRow> dueBetween(Connection c, String fromIso, String lastDayIso, int limit) throws SQLException {
        String sql = LOAN_COLUMNS + ", NULL\n" + LOAN_FROM
                + " WHERE ti.status = 'ACTIVE' AND ti.due_date >= ? AND ti.due_date <= ?"
                + " ORDER BY ti.due_date, ti.id LIMIT ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, fromIso);
            ps.setString(2, lastDayIso);
            ps.setInt(3, limit);
            return rows(ps);
        }
    }

    public int countDueBetween(Connection c, String fromIso, String lastDayIso) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT COUNT(*) FROM transaction_items
                WHERE status = 'ACTIVE' AND due_date >= ? AND due_date <= ?""")) {
            ps.setString(1, fromIso);
            ps.setString(2, lastDayIso);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** Latest audit entries without successful sign-ins (noise). {@code userId} null means everyone's. */
    public List<ActivityRow> recentActivity(Connection c, Long userId, int limit) throws SQLException {
        String sql = """
                SELECT al.created_at, COALESCE(u.full_name, 'System'), al.action, al.details
                FROM audit_logs al LEFT JOIN users u ON u.id = al.user_id
                WHERE al.action <> 'LOGIN_SUCCESS'""" + (userId == null ? "" : " AND al.user_id = ?")
                + " ORDER BY al.id DESC LIMIT ?";
        List<ActivityRow> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            if (userId != null) ps.setLong(i++, userId);
            ps.setInt(i, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ActivityRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
                }
            }
        }
        return rows;
    }

    private static List<LoanRow> rows(PreparedStatement ps) throws SQLException {
        List<LoanRow> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new LoanRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)));
            }
        }
        return rows;
    }
}
