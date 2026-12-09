package com.librarymanagement.database.repositories;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only queries behind the reports. Every query returns plain text cells (null becomes empty) in the column order
 * described on its constant; {@code ReportService} turns them into finished reports.
 *
 * Dates of loans and returns are stored as {@code yyyy-MM-dd} text, so ranges are plain text comparisons. A loan item
 * with status REVERSED (a correction of a mistake) never counts as borrowing. Student names come as three cells:
 * last, first, middle.
 */
public class ReportRepository {

    /** title, author, category, isbn, copies, available, borrowed, damaged, lost, maintenance, "Active"/"Archived" */
    static final String SQL_INVENTORY = """
            SELECT b.title, b.author, COALESCE(c.name, 'Uncategorized'), COALESCE(b.isbn, ''),
                   COUNT(bc.id),
                   COALESCE(SUM(bc.status = 'AVAILABLE'), 0), COALESCE(SUM(bc.status = 'BORROWED'), 0),
                   COALESCE(SUM(bc.status = 'DAMAGED'), 0), COALESCE(SUM(bc.status = 'LOST'), 0),
                   COALESCE(SUM(bc.status = 'MAINTENANCE'), 0),
                   CASE WHEN b.is_archived = 1 THEN 'Archived' ELSE 'Active' END
            FROM books b
            LEFT JOIN categories c ON c.id = b.category_id
            LEFT JOIN book_copies bc ON bc.book_id = b.id
            GROUP BY b.id
            ORDER BY b.title COLLATE NOCASE, b.id
            LIMIT ?""";

    /** copy code, title, author, category */
    static final String SQL_AVAILABLE = """
            SELECT bc.copy_code, b.title, b.author, COALESCE(c.name, 'Uncategorized')
            FROM book_copies bc
            JOIN books b ON b.id = bc.book_id
            LEFT JOIN categories c ON c.id = b.category_id
            WHERE bc.status = 'AVAILABLE' AND b.is_archived = 0
            ORDER BY b.title COLLATE NOCASE, bc.copy_code
            LIMIT ?""";

    /** copy code, title, author, category, acquired (UTC timestamp), notes */
    static final String SQL_COPIES_BY_STATUS = """
            SELECT bc.copy_code, b.title, b.author, COALESCE(c.name, 'Uncategorized'), bc.acquired_at,
                   COALESCE(bc.notes, '')
            FROM book_copies bc
            JOIN books b ON b.id = bc.book_id
            LEFT JOIN categories c ON c.id = b.category_id
            WHERE bc.status = ?
            ORDER BY b.title COLLATE NOCASE, bc.copy_code
            LIMIT ?""";

    /** copy code, title, student no, last, first, middle, issued, due, "Overdue"/"On loan" */
    static final String SQL_BORROWED = """
            SELECT bc.copy_code, b.title, s.student_no, s.last_name, s.first_name, COALESCE(s.middle_name, ''),
                   t.issue_date, ti.due_date, CASE WHEN ti.due_date < ? THEN 'Overdue' ELSE 'On loan' END
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            WHERE ti.status = 'ACTIVE'
            ORDER BY ti.due_date, b.title COLLATE NOCASE, bc.copy_code
            LIMIT ?""";

    /** category, titles, copies, available, borrowed, damaged, lost (archived books left out) */
    static final String SQL_BY_CATEGORY = """
            SELECT COALESCE(c.name, 'Uncategorized'), COUNT(DISTINCT b.id), COUNT(bc.id),
                   COALESCE(SUM(bc.status = 'AVAILABLE'), 0), COALESCE(SUM(bc.status = 'BORROWED'), 0),
                   COALESCE(SUM(bc.status = 'DAMAGED'), 0), COALESCE(SUM(bc.status = 'LOST'), 0)
            FROM books b
            LEFT JOIN categories c ON c.id = b.category_id
            LEFT JOIN book_copies bc ON bc.book_id = b.id
            WHERE b.is_archived = 0
            GROUP BY b.category_id
            ORDER BY COALESCE(c.name, 'Uncategorized') COLLATE NOCASE
            LIMIT ?""";

    /** Days with activity: date, loans (visits), books issued, books returned, books lost. Parameters: from, to, from, to. */
    static final String SQL_BY_DAY = """
            SELECT d, SUM(loans), SUM(issued), SUM(returned), SUM(lost) FROM (
                SELECT t.issue_date AS d, COUNT(DISTINCT t.id) AS loans, COUNT(*) AS issued, 0 AS returned, 0 AS lost
                FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id
                WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?
                GROUP BY t.issue_date
                UNION ALL
                SELECT r.return_date, 0, 0, COUNT(*), COALESCE(SUM(r.condition = 'LOST'), 0)
                FROM returns r JOIN transaction_items ti ON ti.id = r.item_id
                WHERE ti.status <> 'REVERSED' AND r.return_date BETWEEN ? AND ?
                GROUP BY r.return_date)
            GROUP BY d
            ORDER BY d""";

    /** Months with activity: yyyy-MM, borrowers, books issued, returned, lost. Parameters: from, to, from, to. */
    static final String SQL_BY_MONTH = """
            SELECT m, SUM(borrowers), SUM(issued), SUM(returned), SUM(lost) FROM (
                SELECT substr(t.issue_date, 1, 7) AS m, COUNT(DISTINCT t.student_id) AS borrowers, COUNT(*) AS issued,
                       0 AS returned, 0 AS lost
                FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id
                WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?
                GROUP BY substr(t.issue_date, 1, 7)
                UNION ALL
                SELECT substr(r.return_date, 1, 7), 0, 0, COUNT(*), COALESCE(SUM(r.condition = 'LOST'), 0)
                FROM returns r JOIN transaction_items ti ON ti.id = r.item_id
                WHERE ti.status <> 'REVERSED' AND r.return_date BETWEEN ? AND ?
                GROUP BY substr(r.return_date, 1, 7))
            GROUP BY m
            ORDER BY m""";

    /** return date, student no, last, first, middle, title, copy code, due, days late, condition. Parameters: from, to, limit. */
    static final String SQL_RETURNS = """
            SELECT r.return_date, s.student_no, s.last_name, s.first_name, COALESCE(s.middle_name, ''), b.title,
                   bc.copy_code, ti.due_date,
                   CAST(MAX(0, julianday(r.return_date) - julianday(ti.due_date)) AS INTEGER), r.condition
            FROM returns r
            JOIN transaction_items ti ON ti.id = r.item_id
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            WHERE ti.status <> 'REVERSED' AND r.return_date BETWEEN ? AND ?
            ORDER BY r.return_date, r.id
            LIMIT ?""";

    /** title, author, category, times borrowed, different borrowers. Parameters: from, to, limit. */
    static final String SQL_MOST_BORROWED = """
            SELECT b.title, b.author, COALESCE(c.name, 'Uncategorized'), COUNT(*), COUNT(DISTINCT t.student_id)
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            LEFT JOIN categories c ON c.id = b.category_id
            WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?
            GROUP BY b.id
            ORDER BY COUNT(*) DESC, b.title COLLATE NOCASE, b.id
            LIMIT ?""";

    /** Same columns as most borrowed, fewest first; titles never borrowed in the period come first. Parameters: from, to, limit. */
    static final String SQL_LEAST_BORROWED = """
            SELECT b.title, b.author, COALESCE(c.name, 'Uncategorized'), COUNT(x.item_id), COUNT(DISTINCT x.student_id)
            FROM books b
            LEFT JOIN categories c ON c.id = b.category_id
            LEFT JOIN (SELECT bc.book_id AS book_id, ti.id AS item_id, t.student_id AS student_id
                       FROM transaction_items ti
                       JOIN transactions t ON t.id = ti.transaction_id
                       JOIN book_copies bc ON bc.id = ti.copy_id
                       WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?) x ON x.book_id = b.id
            WHERE b.is_archived = 0
            GROUP BY b.id
            ORDER BY COUNT(x.item_id), b.title COLLATE NOCASE, b.id
            LIMIT ?""";

    /** books borrowed, different titles, different borrowers. Parameters: from, to, from, to. */
    static final String SQL_LOAN_TOTALS = """
            SELECT COUNT(*), COUNT(DISTINCT bc.book_id), COUNT(DISTINCT t.student_id)
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?""";

    /** Active titles that nobody borrowed in the period. Parameters: from, to. */
    static final String SQL_UNBORROWED_TITLES = """
            SELECT COUNT(*) FROM books b
            WHERE b.is_archived = 0
              AND NOT EXISTS (SELECT 1 FROM transaction_items ti
                              JOIN transactions t ON t.id = ti.transaction_id
                              JOIN book_copies bc ON bc.id = ti.copy_id
                              WHERE bc.book_id = b.id AND ti.status <> 'REVERSED'
                                AND t.issue_date BETWEEN ? AND ?)""";

    /** student no, last, first, middle, program, grade, section, "ACTIVE"/"INACTIVE", registered (UTC timestamp) */
    static final String SQL_REGISTERED = """
            SELECT student_no, last_name, first_name, COALESCE(middle_name, ''), program_strand, grade_level, section,
                   status, registered_at
            FROM students
            ORDER BY last_name COLLATE NOCASE, first_name COLLATE NOCASE, id
            LIMIT ?""";

    /** student no, last, first, middle, grade, section */
    static final String SQL_STUDENT_HEADER = """
            SELECT student_no, last_name, first_name, COALESCE(middle_name, ''), grade_level, section
            FROM students WHERE id = ?""";

    /** issued, title, copy code, due, returned (or empty), item status, return condition (or empty). Parameters: student, from, to, limit. */
    static final String SQL_STUDENT_HISTORY = """
            SELECT t.issue_date, b.title, bc.copy_code, ti.due_date, COALESCE(r.return_date, ''), ti.status,
                   COALESCE(r.condition, '')
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            LEFT JOIN returns r ON r.item_id = ti.id
            WHERE t.student_id = ? AND ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?
            ORDER BY t.issue_date, ti.id
            LIMIT ?""";

    /** student no, last, first, middle, grade, section, books borrowed in the period, on loan now. Parameters: from, to, limit. */
    static final String SQL_ACTIVE_BORROWERS = """
            SELECT s.student_no, s.last_name, s.first_name, COALESCE(s.middle_name, ''), s.grade_level, s.section,
                   COUNT(*),
                   (SELECT COUNT(*) FROM transaction_items a JOIN transactions ta ON ta.id = a.transaction_id
                    WHERE ta.student_id = s.id AND a.status = 'ACTIVE')
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            WHERE ti.status <> 'REVERSED' AND t.issue_date BETWEEN ? AND ?
            GROUP BY s.id
            ORDER BY COUNT(*) DESC, s.last_name COLLATE NOCASE, s.first_name COLLATE NOCASE, s.id
            LIMIT ?""";

    /** student no, last, first, middle, grade, section, overdue books, oldest due date. Parameters: today, limit. */
    static final String SQL_STUDENTS_OVERDUE = """
            SELECT s.student_no, s.last_name, s.first_name, COALESCE(s.middle_name, ''), s.grade_level, s.section,
                   COUNT(*), MIN(ti.due_date)
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            WHERE ti.status = 'ACTIVE' AND ti.due_date < ?
            GROUP BY s.id
            ORDER BY MIN(ti.due_date), s.last_name COLLATE NOCASE, s.id
            LIMIT ?""";

    /** student no, last, first, middle, title, copy code, issued, due, days overdue. Parameters: today, today, limit. */
    static final String SQL_OVERDUE_BOOKS = """
            SELECT s.student_no, s.last_name, s.first_name, COALESCE(s.middle_name, ''), b.title, bc.copy_code,
                   t.issue_date, ti.due_date, CAST(julianday(?) - julianday(ti.due_date) AS INTEGER)
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            JOIN book_copies bc ON bc.id = ti.copy_id
            JOIN books b ON b.id = bc.book_id
            WHERE ti.status = 'ACTIVE' AND ti.due_date < ?
            ORDER BY ti.due_date, s.last_name COLLATE NOCASE, b.title COLLATE NOCASE
            LIMIT ?""";

    /** student no, days overdue, one row per overdue book. Parameters: today, today, limit. */
    static final String SQL_OVERDUE_DAYS = """
            SELECT s.student_no, CAST(julianday(?) - julianday(ti.due_date) AS INTEGER)
            FROM transaction_items ti
            JOIN transactions t ON t.id = ti.transaction_id
            JOIN students s ON s.id = t.student_id
            WHERE ti.status = 'ACTIVE' AND ti.due_date < ?
            ORDER BY ti.due_date
            LIMIT ?""";

    // ------------------------------------------------------------------ queries

    public List<List<String>> inventory(Connection c, int limit) throws SQLException {
        return run(c, SQL_INVENTORY, limit);
    }

    public List<List<String>> availableCopies(Connection c, int limit) throws SQLException {
        return run(c, SQL_AVAILABLE, limit);
    }

    /** @param status DAMAGED or LOST */
    public List<List<String>> copiesByStatus(Connection c, String status, int limit) throws SQLException {
        return run(c, SQL_COPIES_BY_STATUS, status, limit);
    }

    public List<List<String>> borrowedCopies(Connection c, String today, int limit) throws SQLException {
        return run(c, SQL_BORROWED, today, limit);
    }

    public List<List<String>> byCategory(Connection c, int limit) throws SQLException {
        return run(c, SQL_BY_CATEGORY, limit);
    }

    public List<List<String>> activityByDay(Connection c, String from, String to) throws SQLException {
        return run(c, SQL_BY_DAY, from, to, from, to);
    }

    public List<List<String>> activityByMonth(Connection c, String from, String to) throws SQLException {
        return run(c, SQL_BY_MONTH, from, to, from, to);
    }

    public List<List<String>> returns(Connection c, String from, String to, int limit) throws SQLException {
        return run(c, SQL_RETURNS, from, to, limit);
    }

    public List<List<String>> mostBorrowed(Connection c, String from, String to, int limit) throws SQLException {
        return run(c, SQL_MOST_BORROWED, from, to, limit);
    }

    public List<List<String>> leastBorrowed(Connection c, String from, String to, int limit) throws SQLException {
        return run(c, SQL_LEAST_BORROWED, from, to, limit);
    }

    /** @return books borrowed, different titles, different borrowers */
    public List<String> loanTotals(Connection c, String from, String to) throws SQLException {
        return run(c, SQL_LOAN_TOTALS, from, to).get(0);
    }

    public int unborrowedTitles(Connection c, String from, String to) throws SQLException {
        return Integer.parseInt(run(c, SQL_UNBORROWED_TITLES, from, to).get(0).get(0));
    }

    public List<List<String>> registered(Connection c, int limit) throws SQLException {
        return run(c, SQL_REGISTERED, limit);
    }

    /** @return the student's header cells, or an empty list when there is no such student */
    public List<String> studentHeader(Connection c, long studentId) throws SQLException {
        List<List<String>> rows = run(c, SQL_STUDENT_HEADER, studentId);
        return rows.isEmpty() ? List.of() : rows.get(0);
    }

    public List<List<String>> studentHistory(Connection c, long studentId, String from, String to, int limit)
            throws SQLException {
        return run(c, SQL_STUDENT_HISTORY, studentId, from, to, limit);
    }

    public List<List<String>> activeBorrowers(Connection c, String from, String to, int limit) throws SQLException {
        return run(c, SQL_ACTIVE_BORROWERS, from, to, limit);
    }

    public List<List<String>> studentsWithOverdue(Connection c, String today, int limit) throws SQLException {
        return run(c, SQL_STUDENTS_OVERDUE, today, limit);
    }

    public List<List<String>> overdueBooks(Connection c, String today, int limit) throws SQLException {
        return run(c, SQL_OVERDUE_BOOKS, today, today, limit);
    }

    public List<List<String>> overdueDays(Connection c, String today, int limit) throws SQLException {
        return run(c, SQL_OVERDUE_DAYS, today, today, limit);
    }

    // ------------------------------------------------------------------ helper

    private static List<List<String>> run(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                int columns = rs.getMetaData().getColumnCount();
                List<List<String>> rows = new ArrayList<>();
                while (rs.next()) {
                    List<String> row = new ArrayList<>(columns);
                    for (int i = 1; i <= columns; i++) {
                        String value = rs.getString(i);
                        row.add(value == null ? "" : value);
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }
}
