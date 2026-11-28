package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.UserRepository;
import com.librarymanagement.security.AuthorizationException;
import com.librarymanagement.security.PasswordHasher;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.BookService;
import com.librarymanagement.services.BookService.BookInput;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.CirculationService.Eligibility;
import com.librarymanagement.services.CirculationService.IssueReceipt;
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.CirculationService.LoanPolicy;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CirculationServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }   // noon UTC: the same date in almost every time zone
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    CirculationService svc;
    StudentService students;
    BookService books;
    Session admin;
    Session librarian;
    Session assistant;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tmp.resolve("t.db"));
        new MigrationRunner(db).migrate();
        Clock clock = new FixedClock();
        PasswordHasher hasher = new PasswordHasher();
        UserRepository users = new UserRepository();
        AuditRepository audit = new AuditRepository();
        new SetupService(db, users, audit, hasher).createInitialAdministrator("admin", "Admin", PW.toCharArray(), PW.toCharArray());
        db.inTransaction(c -> {
            users.insert(c, "lib", hasher.hash(PW.toCharArray()), "Lib", 2);
            users.insert(c, "asst", hasher.hash(PW.toCharArray()), "Asst", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        librarian = auth.login("lib", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        students = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        books = new BookService(db, new BookRepository(), audit, clock);
        svc = new CirculationService(db, new CirculationRepository(), new StudentRepository(), new SettingsRepository(), audit, clock);
    }

    // ---- helpers
    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", "0917-secret-contact"));
    }

    /** Creates a book with the given number of copies and returns the copy ids. */
    List<Long> copiesOf(String title, int copies) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), copies);
        return books.copies(admin, id).stream().map(c -> c.id()).toList();
    }

    long oneCopy(String title) {
        return copiesOf(title, 1).get(0);
    }

    IssueReceipt issue(long studentId, LocalDate due, Long... copyIds) {
        return svc.issue(admin, new IssueRequest(studentId, List.of(copyIds), due));
    }

    LocalDate due(int days) {
        return TODAY.plusDays(days);
    }

    int count(String sql, Object... args) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getInt(1); }
        }
    }

    String text(String sql, Object... args) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    void sql(String sql, Object... args) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        }
    }

    void setting(String key, String value) throws Exception {
        sql("UPDATE system_settings SET value = ? WHERE key = ?", value, key);
    }

    String copyStatus(long copyId) throws Exception {
        return text("SELECT status FROM book_copies WHERE id = ?", copyId);
    }

    /** Records a loan directly (as if issued earlier) with any due date, even one already past. */
    void lendRaw(long studentId, long copyId, String dueDate) {
        db.inTransaction(c -> {
            long txId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO transactions(student_id, issued_by, issue_date) VALUES(?, 1, '2026-10-01')", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); txId = k.getLong(1); }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO transaction_items(transaction_id, copy_id, due_date) VALUES(?, ?, ?)")) {
                ps.setLong(1, txId);
                ps.setLong(2, copyId);
                ps.setString(3, dueDate);
                ps.executeUpdate();
            }
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE book_copies SET status = 'BORROWED' WHERE id = " + copyId);
            }
            return null;
        });
    }

    // ---- policy
    @Test
    void policyDefaultsComeFromSettings() throws Exception {
        LoanPolicy p = svc.policy(admin);
        assertEquals(3, p.maxActive());
        assertEquals(14, p.defaultDays());
        assertEquals(60, p.maxDays());
        assertTrue(p.blockWhenOverdue());
        assertEquals(TODAY, p.today());
        assertEquals(TODAY.plusDays(14), p.defaultDueDate());
        assertEquals(TODAY.plusDays(60), p.latestDueDate());

        setting("loan.max_active", "5");
        setting("loan.default_days", "7");
        setting("loan.block_when_overdue", "false");
        sql("INSERT INTO system_settings(key, value) VALUES('loan.max_days', '30')");
        LoanPolicy changed = svc.policy(admin);
        assertEquals(5, changed.maxActive());
        assertEquals(TODAY.plusDays(7), changed.defaultDueDate());
        assertFalse(changed.blockWhenOverdue());
        assertEquals(TODAY.plusDays(30), changed.latestDueDate());
    }

    @Test
    void nonsenseSettingsFallBackToSafeValues() throws Exception {
        setting("loan.max_active", "many");
        setting("loan.default_days", "0");
        LoanPolicy p = svc.policy(admin);
        assertEquals(3, p.maxActive());
        assertEquals(1, p.defaultDays());   // never below one day
        assertTrue(p.maxDays() >= p.defaultDays());
    }

    // ---- successful issue
    @Test
    void issuingRecordsTheLoanAndMarksTheCopyBorrowed() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");

        IssueReceipt receipt = issue(ana, due(14), copy);

        assertEquals("Reyes, Ana M.", receipt.studentName());
        assertEquals("2026-11-23", receipt.issueDate());
        assertEquals(1, receipt.items().size());
        assertEquals("Dune", receipt.items().get(0).bookTitle());
        assertEquals("2026-12-07", receipt.items().get(0).dueDate());

        assertEquals("BORROWED", copyStatus(copy));
        assertEquals(1, count("SELECT COUNT(*) FROM transactions WHERE id = ? AND student_id = ? AND issued_by = ? AND issue_date = '2026-11-23'",
                receipt.transactionId(), ana, admin.userId()));
        assertEquals("ACTIVE", text("SELECT status FROM transaction_items WHERE transaction_id = ?", receipt.transactionId()));
        assertEquals("2026-12-07", text("SELECT due_date FROM transaction_items WHERE transaction_id = ?", receipt.transactionId()));
        assertEquals(1, svc.eligibility(admin, ana).currentLoans());
    }

    @Test
    void severalCopiesAreOneTransaction() throws Exception {
        long ana = student("Ana", "Reyes");
        long a = oneCopy("Dune");
        long b = oneCopy("Emma");
        IssueReceipt receipt = issue(ana, due(7), a, b);

        assertEquals(2, receipt.items().size());
        assertEquals(1, count("SELECT COUNT(*) FROM transactions"));
        assertEquals(2, count("SELECT COUNT(*) FROM transaction_items WHERE transaction_id = ?", receipt.transactionId()));
        assertEquals("BORROWED", copyStatus(a));
        assertEquals("BORROWED", copyStatus(b));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_ISSUED'"));
    }

    @Test
    void auditNamesTheStudentAndCopiesButNotContactDetails() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        issue(ana, due(14), copy);
        String details = text("SELECT details FROM audit_logs WHERE action = 'LOAN_ISSUED'");
        assertTrue(details.contains("2026-00001"));
        assertTrue(details.contains("B000001-01"));
        assertTrue(details.contains("2026-12-07"));
        assertFalse(details.contains("secret-contact"));
    }

    @Test
    void assistantsAndLibrariansMayIssue() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        assertDoesNotThrow(() -> svc.issue(assistant, new IssueRequest(ana, List.of(oneCopy("Dune")), due(14))));
        assertDoesNotThrow(() -> svc.issue(librarian, new IssueRequest(ben, List.of(oneCopy("Emma")), due(14))));
    }

    @Test
    void sessionWithoutIssuePermissionIsRefused() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        Session viewer = new Session(9, "v", "V", "CUSTOM", EnumSet.of(Permission.BOOK_VIEW),
                Duration.ofMinutes(5), Instant.now(), false);
        assertThrows(AuthorizationException.class, () -> svc.issue(viewer, new IssueRequest(ana, List.of(copy), due(14))));
        assertThrows(AuthorizationException.class, () -> svc.policy(viewer));
        assertThrows(AuthorizationException.class, () -> svc.eligibility(viewer, ana));
        assertEquals("AVAILABLE", copyStatus(copy));
    }

    // ---- eligibility and limits
    @Test
    void eligibilityDescribesTheStudent() throws Exception {
        long ana = student("Ana", "Reyes");
        Eligibility e = svc.eligibility(admin, ana);
        assertEquals("2026-00001", e.studentNo());
        assertEquals("Reyes, Ana M.", e.name());
        assertEquals("Grade 11", e.grade());
        assertTrue(e.active());
        assertEquals(0, e.currentLoans());
        assertEquals(3, e.remaining());
        assertTrue(e.canBorrow());
        assertTrue(e.blockers().isEmpty());
        assertThrows(ValidationException.class, () -> svc.eligibility(admin, 9999));
    }

    @Test
    void borrowingLimitIsEnforced() throws Exception {
        long ana = student("Ana", "Reyes");
        issue(ana, due(14), oneCopy("B1"), oneCopy("B2"), oneCopy("B3"));

        Eligibility e = svc.eligibility(admin, ana);
        assertEquals(0, e.remaining());
        assertFalse(e.canBorrow());
        assertTrue(e.blockers().get(0).contains("limit"));
        assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), oneCopy("B4")));
        assertEquals(3, count("SELECT COUNT(*) FROM transaction_items"));
    }

    @Test
    void askingForMoreThanTheRemainingAllowanceChangesNothing() throws Exception {
        long ana = student("Ana", "Reyes");
        issue(ana, due(14), oneCopy("B1"), oneCopy("B2"));            // 2 of 3 used
        long c3 = oneCopy("B3");
        long c4 = oneCopy("B4");

        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), c3, c4));
        assertTrue(e.getMessage().contains("only 1 more"));
        assertEquals("AVAILABLE", copyStatus(c3));
        assertEquals("AVAILABLE", copyStatus(c4));
        assertEquals(1, count("SELECT COUNT(*) FROM transactions"));
        assertDoesNotThrow(() -> issue(ana, due(14), c3));            // one more is fine
    }

    @Test
    void limitComesFromTheSetting() throws Exception {
        setting("loan.max_active", "1");
        long ana = student("Ana", "Reyes");
        issue(ana, due(14), oneCopy("B1"));
        assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), oneCopy("B2")));
    }

    @Test
    void returnedBooksNoLongerCountTowardTheLimit() throws Exception {
        long ana = student("Ana", "Reyes");
        IssueReceipt r = issue(ana, due(14), oneCopy("B1"), oneCopy("B2"), oneCopy("B3"));
        assertEquals(0, svc.eligibility(admin, ana).remaining());

        long itemId = Long.parseLong(text("SELECT id FROM transaction_items WHERE transaction_id = ? ORDER BY id LIMIT 1", r.transactionId()));
        long copyId = Long.parseLong(text("SELECT copy_id FROM transaction_items WHERE id = ?", itemId));
        sql("INSERT INTO returns(item_id, return_date, condition, processed_by) VALUES(?, '2026-11-24', 'GOOD', 1)", itemId);
        sql("UPDATE transaction_items SET status = 'RETURNED' WHERE id = ?", itemId);
        sql("UPDATE book_copies SET status = 'AVAILABLE' WHERE id = ?", copyId);

        assertEquals(1, svc.eligibility(admin, ana).remaining());
        assertDoesNotThrow(() -> issue(ana, due(14), oneCopy("B4")));
    }

    @Test
    void inactiveStudentsCannotBorrow() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        students.setActive(admin, ana, false);

        Eligibility e = svc.eligibility(admin, ana);
        assertFalse(e.active());
        assertFalse(e.canBorrow());
        assertTrue(e.blockers().get(0).contains("inactive"));
        assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), copy));
        assertEquals("AVAILABLE", copyStatus(copy));
    }

    @Test
    void overdueBooksBlockFurtherBorrowingWhenTheSettingIsOn() throws Exception {
        long ana = student("Ana", "Reyes");
        lendRaw(ana, oneCopy("Old loan"), "2026-11-10");               // overdue
        long copy = oneCopy("Dune");

        Eligibility e = svc.eligibility(admin, ana);
        assertEquals(1, e.overdueLoans());
        assertFalse(e.canBorrow());
        assertTrue(e.blockers().get(0).contains("overdue"));
        assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), copy));

        setting("loan.block_when_overdue", "false");
        assertTrue(svc.eligibility(admin, ana).canBorrow());
        assertDoesNotThrow(() -> issue(ana, due(14), copy));
    }

    @Test
    void aLoanDueTodayIsNotYetOverdue() throws Exception {
        long ana = student("Ana", "Reyes");
        lendRaw(ana, oneCopy("Due today"), TODAY.toString());
        assertEquals(0, svc.eligibility(admin, ana).overdueLoans());
        assertTrue(svc.eligibility(admin, ana).canBorrow());
    }

    @Test
    void anotherStudentsOverdueBookDoesNotBlockThisStudent() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        lendRaw(ben, oneCopy("Old loan"), "2026-11-10");
        assertTrue(svc.eligibility(admin, ana).canBorrow());
    }

    // ---- copies
    @Test
    void aBorrowedCopyCannotBeIssuedAgain() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long copy = oneCopy("Dune");
        issue(ana, due(14), copy);

        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> issue(ben, due(14), copy));
        assertTrue(e.getMessage().contains("not available"));
        assertEquals(1, count("SELECT COUNT(*) FROM transaction_items"));
    }

    @Test
    void damagedLostAndMaintenanceCopiesCannotBeIssued() throws Exception {
        long ana = student("Ana", "Reyes");
        List<Long> copies = copiesOf("Dune", 3);
        books.updateCopy(admin, copies.get(0), "DAMAGED", "");
        books.updateCopy(admin, copies.get(1), "LOST", "");
        books.updateCopy(admin, copies.get(2), "MAINTENANCE", "");
        for (long copy : copies) {
            assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), copy));
        }
        assertEquals(0, count("SELECT COUNT(*) FROM transactions"));
    }

    @Test
    void copiesOfArchivedBooksCannotBeIssued() throws Exception {
        long ana = student("Ana", "Reyes");
        long bookId = books.create(admin, new BookInput("", "Dune", "Herbert", "", null, null, ""), 1);
        long copy = books.copies(admin, bookId).get(0).id();
        books.setArchived(admin, bookId, true);

        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), copy));
        assertTrue(e.getMessage().contains("archived"));
        assertEquals("AVAILABLE", copyStatus(copy));
    }

    @Test
    void oneBadCopyRollsBackTheWholeIssue() throws Exception {
        long ana = student("Ana", "Reyes");
        long good = oneCopy("Dune");
        long bad = oneCopy("Emma");
        books.updateCopy(admin, bad, "DAMAGED", "");

        assertThrows(BusinessRuleException.class, () -> issue(ana, due(14), good, bad));
        assertEquals("AVAILABLE", copyStatus(good));
        assertEquals(0, count("SELECT COUNT(*) FROM transactions"));
        assertEquals(0, count("SELECT COUNT(*) FROM transaction_items"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_ISSUED'"));
    }

    // ---- request validation
    @Test
    void invalidRequestsAreRejected() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");

        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(ana, List.of(), due(14))));
        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(ana, null, due(14))));
        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(ana, List.of(copy, copy), due(14))));
        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(ana, List.of(copy), null)));
        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(9999, List.of(copy), due(14))));
        assertThrows(ValidationException.class, () -> svc.issue(admin, new IssueRequest(ana, List.of(9999L), due(14))));
        assertThrows(ValidationException.class, () -> svc.issue(admin,
                new IssueRequest(ana, java.util.stream.LongStream.rangeClosed(1, 21).boxed().toList(), due(14))));
        assertEquals("AVAILABLE", copyStatus(copy));
        assertEquals(0, count("SELECT COUNT(*) FROM transactions"));
    }

    @Test
    void dueDateMustBeAfterTodayAndWithinTheMaximumLoan() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");

        assertThrows(ValidationException.class, () -> issue(ana, TODAY, copy));              // due today
        assertThrows(ValidationException.class, () -> issue(ana, due(-3), copy));            // in the past
        ValidationException tooLong = assertThrows(ValidationException.class, () -> issue(ana, due(61), copy));
        assertTrue(tooLong.getMessage().contains("60"));
        assertEquals("AVAILABLE", copyStatus(copy));

        assertDoesNotThrow(() -> issue(ana, due(60), copy));                                 // the limit itself is allowed
    }

    @Test
    void tomorrowIsTheEarliestDueDate() throws Exception {
        long ana = student("Ana", "Reyes");
        IssueReceipt r = issue(ana, due(1), oneCopy("Dune"));
        assertEquals("2026-11-24", r.items().get(0).dueDate());
    }
}
