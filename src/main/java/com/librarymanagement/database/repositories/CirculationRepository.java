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

/** SQL for issuing books. Callers supply the connection so the whole operation is one transaction. */
public class CirculationRepository {

    public record CopyForIssue(long id, String code, String status, long bookId, String title, boolean archived) {}

    /** A loan item with everything needed to show or process a return. */
    public record LoanItemRecord(long itemId, String itemStatus, long copyId, String copyCode, String bookTitle,
                                 String studentNo, String firstName, String middleName, String lastName,
                                 String issueDate, String dueDate, int renewalCount, boolean studentActive) {}

    private static final String LOAN_SELECT = """
            SELECT ti.id, ti.status, bc.id, bc.copy_code, b.title, s.student_no, s.first_name, s.middle_name,
                   s.last_name, t.issue_date, ti.due_date, ti.renewal_count, s.status
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id""";

    public Optional<LoanItemRecord> findLoanItem(Connection c, long itemId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(LOAN_SELECT + " WHERE ti.id = ?")) {
            ps.setLong(1, itemId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapLoan(rs)) : Optional.empty();
            }
        }
    }

    /** Active (not yet returned) loans, oldest due date first. */
    public List<LoanItemRecord> activeLoans(Connection c, String search, boolean overdueOnly, String todayIso,
                                            int offset, int limit) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = activeWhere(search, overdueOnly, todayIso, params);
        List<LoanItemRecord> rows = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(LOAN_SELECT + where + " ORDER BY ti.due_date, ti.id LIMIT ? OFFSET ?")) {
            int i = bind(ps, params);
            ps.setInt(i++, limit);
            ps.setInt(i, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(mapLoan(rs));
            }
        }
        return rows;
    }

    public int countActiveLoans(Connection c, String search, boolean overdueOnly, String todayIso) throws SQLException {
        List<Object> params = new ArrayList<>();
        String where = activeWhere(search, overdueOnly, todayIso, params);
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT COUNT(*) FROM transaction_items ti
                JOIN transactions t ON t.id = ti.transaction_id
                JOIN students s ON s.id = t.student_id
                JOIN book_copies bc ON bc.id = ti.copy_id
                JOIN books b ON b.id = bc.book_id""" + where)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private static String activeWhere(String search, boolean overdueOnly, String todayIso, List<Object> params) {
        StringBuilder where = new StringBuilder(" WHERE ti.status = 'ACTIVE'");
        if (overdueOnly) {
            where.append(" AND ti.due_date < ?");
            params.add(todayIso);
        }
        if (search != null && !search.isBlank()) {
            String like = SqlText.likeContains(search);
            where.append(" AND (s.student_no LIKE ? ESCAPE '\\'"
                    + " OR (s.first_name || ' ' || s.last_name) LIKE ? ESCAPE '\\'"
                    + " OR (s.last_name || ', ' || s.first_name) LIKE ? ESCAPE '\\'"
                    + " OR b.title LIKE ? ESCAPE '\\'"
                    + " OR bc.copy_code LIKE ? ESCAPE '\\'"
                    + " OR COALESCE(b.isbn, '') LIKE ? ESCAPE '\\')");
            for (int i = 0; i < 6; i++) params.add(like);
        }
        return where.toString();
    }

    private static int bind(PreparedStatement ps, List<Object> params) throws SQLException {
        int i = 1;
        for (Object p : params) ps.setObject(i++, p);
        return i;
    }

    private static LoanItemRecord mapLoan(ResultSet rs) throws SQLException {
        return new LoanItemRecord(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getString(5),
                rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11),
                rs.getInt(12), "ACTIVE".equals(rs.getString(13)));
    }

    public long insertReturn(Connection c, long itemId, String returnDate, String condition, long processedBy,
                             String notes) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO returns(item_id, return_date, condition, processed_by, notes) VALUES(?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, itemId);
            ps.setString(2, returnDate);
            ps.setString(3, condition);
            ps.setLong(4, processedBy);
            ps.setString(5, notes == null || notes.isEmpty() ? null : notes);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    /** Moves the due date of an open loan and counts the renewal. Returns false if the loan is not open. */
    public boolean renewLoan(Connection c, long itemId, String newDueDate) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                UPDATE transaction_items SET due_date = ?, renewal_count = renewal_count + 1
                WHERE id = ? AND status = 'ACTIVE'""")) {
            ps.setString(1, newDueDate);
            ps.setLong(2, itemId);
            return ps.executeUpdate() == 1;
        }
    }

    /** Closes the loan item ('RETURNED' or 'LOST'). Must run before the copy leaves BORROWED. */
    public void setItemStatus(Connection c, long itemId, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE transaction_items SET status = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setLong(2, itemId);
            ps.executeUpdate();
        }
    }

    public void setCopyStatus(Connection c, long copyId, String status) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE book_copies SET status = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setLong(2, copyId);
            ps.executeUpdate();
        }
    }

    public Optional<CopyForIssue> findCopyForIssue(Connection c, long copyId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
                SELECT bc.id, bc.copy_code, bc.status, b.id, b.title, b.is_archived
                FROM book_copies bc JOIN books b ON b.id = bc.book_id WHERE bc.id = ?""")) {
            ps.setLong(1, copyId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new CopyForIssue(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                                rs.getString(5), rs.getInt(6) == 1))
                        : Optional.empty();
            }
        }
    }

    public long insertTransaction(Connection c, long studentId, long issuedBy, String issueDate) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO transactions(student_id, issued_by, issue_date) VALUES(?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, studentId);
            ps.setLong(2, issuedBy);
            ps.setString(3, issueDate);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    public long insertItem(Connection c, long transactionId, long copyId, String dueDate) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO transaction_items(transaction_id, copy_id, due_date) VALUES(?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, transactionId);
            ps.setLong(2, copyId);
            ps.setString(3, dueDate);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    /** Must run after the loan item exists: the database refuses BORROWED without an active loan. */
    public void markCopyBorrowed(Connection c, long copyId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE book_copies SET status = 'BORROWED' WHERE id = ?")) {
            ps.setLong(1, copyId);
            ps.executeUpdate();
        }
    }
}
