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
import com.librarymanagement.services.CirculationService.ActiveLoan;
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.CirculationService.ReturnReceipt;
import com.librarymanagement.services.CirculationService.ReturnRequest;
import com.librarymanagement.services.PageResult;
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

class ReturnServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    CirculationService svc;
    StudentService students;
    BookService books;
    Session admin;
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
            users.insert(c, "asst", hasher.hash(PW.toCharArray()), "Asst", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        students = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        books = new BookService(db, new BookRepository(), audit, clock);
        svc = new CirculationService(db, new CirculationRepository(), new StudentRepository(), new SettingsRepository(), audit, clock);
    }

    // ---- helpers
    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    /** Issues a copy today with the given due date and returns the loan item id. */
    long lend(long studentId, long copyId, int dueInDays) throws Exception {
        svc.issue(admin, new IssueRequest(studentId, List.of(copyId), TODAY.plusDays(dueInDays)));
        return itemOf(copyId);
    }

    /** Records a loan directly, as if issued on an earlier date (possibly already overdue). */
    long lendRaw(long studentId, long copyId, String issueDate, String dueDate) throws Exception {
        db.inTransaction(c -> {
            long txId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO transactions(student_id, issued_by, issue_date) VALUES(?, 1, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setString(2, issueDate);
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
        return itemOf(copyId);
    }

    long itemOf(long copyId) throws Exception {
        return Long.parseLong(text("SELECT id FROM transaction_items WHERE copy_id = ? ORDER BY id DESC LIMIT 1", copyId));
    }

    ReturnReceipt giveBack(long itemId, ReturnCondition condition, String notes) {
        return svc.returnLoan(admin, new ReturnRequest(itemId, condition, null, notes));
    }

    int count(String sql, Object... args) throws Exception {
        return Integer.parseInt(text(sql, args));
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

    String copyStatus(long copyId) throws Exception {
        return text("SELECT status FROM book_copies WHERE id = ?", copyId);
    }

    PageResult<ActiveLoan> active(String search, boolean overdueOnly) {
        return svc.activeLoans(admin, search, overdueOnly, 0, 50);
    }

    // ---- the list of active loans
    @Test
    void activeLoansListMostOverdueFirstWithOverdueInfo() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        lend(ana, oneCopy("Not due yet"), 10);
        lendRaw(ben, oneCopy("Two weeks late"), "2026-10-01", "2026-11-09");
        lendRaw(ana, oneCopy("Due today"), "2026-11-01", "2026-11-23");

        PageResult<ActiveLoan> loans = active("", false);
        assertEquals(3, loans.total());
        assertEquals(List.of("Two weeks late", "Due today", "Not due yet"),
                loans.items().stream().map(ActiveLoan::bookTitle).toList());

        ActiveLoan late = loans.items().get(0);
        assertTrue(late.overdue());
        assertEquals(14, late.daysOverdue());
        assertEquals("Cruz, Ben M.", late.studentName());
        assertEquals("2026-00002", late.studentNo());
        assertEquals("2026-11-09", late.dueDate());
        assertFalse(loans.items().get(1).overdue());   // due today is not overdue yet
        assertEquals(0, loans.items().get(1).daysOverdue());
    }

    @Test
    void overdueOnlyAndSearchFilters() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        lend(ana, oneCopy("Dune"), 10);
        lendRaw(ben, oneCopy("Emma"), "2026-10-01", "2026-11-09");

        assertEquals(1, active("", true).total());
        assertEquals("Emma", active("", true).items().get(0).bookTitle());

        assertEquals(1, active("2026-00001", false).total());     // by student ID
        assertEquals(1, active("Reyes, Ana", false).total());     // "Last, First"
        assertEquals(1, active("ben cruz", false).total());       // "First Last"
        assertEquals(1, active("dune", false).total());           // by title
        assertEquals(1, active("B000002-01", false).total());     // by copy code
        assertEquals(0, active("2026-00001", true).total());      // filters combine
        assertEquals(0, active("%", false).total());              // wildcards are literal
        assertEquals(0, active("' OR 1=1 --", false).total());
    }

    @Test
    void activeLoansArePaged() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long cy = student("Cy", "Lim");
        for (int i = 0; i < 2; i++) {
            lend(ana, oneCopy("A" + i), 5 + i);
            lend(ben, oneCopy("B" + i), 5 + i);
            lend(cy, oneCopy("C" + i), 5 + i);
        }
        PageResult<ActiveLoan> first = svc.activeLoans(admin, "", false, 0, 4);
        assertEquals(6, first.total());
        assertEquals(4, first.items().size());
        assertEquals(2, svc.activeLoans(admin, "", false, 4, 4).items().size());
    }

    // ---- returning
    @Test
    void goodReturnMakesTheCopyAvailableAndFreesTheStudent() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);
        assertEquals(2, svc.eligibility(admin, ana).remaining());

        ReturnReceipt r = giveBack(item, ReturnCondition.GOOD, "");

        assertEquals("Dune", r.bookTitle());
        assertEquals("2026-11-23", r.returnDate());
        assertEquals("AVAILABLE", r.copyStatus());
        assertEquals(0, r.daysLate());
        assertEquals("AVAILABLE", copyStatus(copy));
        assertEquals("RETURNED", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals("GOOD", text("SELECT condition FROM returns WHERE item_id = ?", item));
        assertEquals("2026-11-23", text("SELECT return_date FROM returns WHERE item_id = ?", item));
        assertEquals(1, count("SELECT COUNT(*) FROM returns WHERE item_id = ? AND processed_by = ?", item, admin.userId()));
        assertEquals(3, svc.eligibility(admin, ana).remaining());
        assertEquals(0, active("", false).total());
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_RETURNED'"));
    }

    @Test
    void aReturnedCopyCanBeLentAgain() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long copy = oneCopy("Dune");
        giveBack(lend(ana, copy, 14), ReturnCondition.GOOD, "");
        assertDoesNotThrow(() -> lend(ben, copy, 14));
        assertEquals("BORROWED", copyStatus(copy));
    }

    @Test
    void minorDamageKeepsTheCopyAvailableButNeedsANote() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);

        assertThrows(ValidationException.class, () -> giveBack(item, ReturnCondition.MINOR_DAMAGE, ""));
        assertThrows(ValidationException.class, () -> giveBack(item, ReturnCondition.MINOR_DAMAGE, "  ab "));
        assertEquals("BORROWED", copyStatus(copy));            // nothing changed
        assertEquals(0, count("SELECT COUNT(*) FROM returns"));

        ReturnReceipt r = giveBack(item, ReturnCondition.MINOR_DAMAGE, "  bent   corner ");
        assertEquals("AVAILABLE", r.copyStatus());
        assertEquals("AVAILABLE", copyStatus(copy));
        assertEquals("bent corner", text("SELECT notes FROM returns WHERE item_id = ?", item));
        assertEquals("MINOR_DAMAGE", text("SELECT condition FROM returns WHERE item_id = ?", item));
    }

    @Test
    void damagedReturnDoesNotMakeTheCopyAvailable() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);

        assertThrows(ValidationException.class, () -> giveBack(item, ReturnCondition.DAMAGED, ""));
        ReturnReceipt r = giveBack(item, ReturnCondition.DAMAGED, "water damage");

        assertEquals("DAMAGED", r.copyStatus());
        assertEquals("DAMAGED", copyStatus(copy));
        assertEquals("RETURNED", text("SELECT status FROM transaction_items WHERE id = ?", item));
        long ben = student("Ben", "Cruz");
        assertThrows(BusinessRuleException.class, () -> lend(ben, copy, 14));     // cannot be issued again
        assertEquals(0, books.get(admin, Long.parseLong(text("SELECT book_id FROM book_copies WHERE id = ?", copy))).availableCopies());
    }

    @Test
    void damagedReturnGoesToMaintenanceWhenTheSettingIsOn() throws Exception {
        sql("UPDATE system_settings SET value = 'true' WHERE key = 'return.damaged_to_maintenance'");
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        ReturnReceipt r = giveBack(lend(ana, copy, 14), ReturnCondition.DAMAGED, "cover off");
        assertEquals("MAINTENANCE", r.copyStatus());
        assertEquals("MAINTENANCE", copyStatus(copy));
    }

    @Test
    void lostReturnClosesTheLoanAndMarksTheCopyLost() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);

        assertThrows(ValidationException.class, () -> giveBack(item, ReturnCondition.LOST, ""));
        ReturnReceipt r = giveBack(item, ReturnCondition.LOST, "lost on the bus");

        assertEquals("LOST", r.copyStatus());
        assertEquals("LOST", copyStatus(copy));
        assertEquals("LOST", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals("LOST", text("SELECT condition FROM returns WHERE item_id = ?", item));
        assertEquals(0, active("", false).total());
        assertEquals(3, svc.eligibility(admin, ana).remaining());
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_MARKED_LOST'"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_RETURNED'"));
        // the student's history shows the loss
        assertEquals("LOST", students.loans(admin, ana, 0, 10).items().get(0).state());
    }

    // ---- late returns and dates
    @Test
    void lateReturnsAreRecordedAsLateWithoutAnyFine() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lendRaw(ana, oneCopy("Dune"), "2026-10-20", "2026-11-10");

        ReturnReceipt r = giveBack(item, ReturnCondition.GOOD, "");
        assertEquals(13, r.daysLate());
        assertEquals("AVAILABLE", r.copyStatus());
        String details = text("SELECT details FROM audit_logs WHERE action = 'LOAN_RETURNED'");
        assertTrue(details.contains("days_late=13"));
        assertTrue(details.contains("2026-00001"));
    }

    @Test
    void returningAnOverdueBookUnblocksTheStudent() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lendRaw(ana, oneCopy("Old loan"), "2026-10-20", "2026-11-10");
        assertFalse(svc.eligibility(admin, ana).canBorrow());
        giveBack(item, ReturnCondition.GOOD, "");
        assertTrue(svc.eligibility(admin, ana).canBorrow());
    }

    @Test
    void anEarlierReturnDateCanBeRecorded() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lendRaw(ana, oneCopy("Dune"), "2026-10-20", "2026-11-10");

        ReturnReceipt r = svc.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, LocalDate.of(2026, 11, 12), ""));
        assertEquals("2026-11-12", r.returnDate());
        assertEquals(2, r.daysLate());
        assertEquals("2026-11-12", text("SELECT return_date FROM returns WHERE item_id = ?", item));
    }

    @Test
    void returnDateCannotBeInTheFutureOrBeforeTheIssueDate() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lendRaw(ana, copy, "2026-11-01", "2026-11-30");

        assertThrows(ValidationException.class, () ->
                svc.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, TODAY.plusDays(1), "")));
        assertThrows(ValidationException.class, () ->
                svc.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, LocalDate.of(2026, 10, 31), "")));
        assertEquals("BORROWED", copyStatus(copy));
        assertDoesNotThrow(() ->
                svc.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, LocalDate.of(2026, 11, 1), "")));   // issue day itself is fine
    }

    // ---- guarding against bad returns
    @Test
    void aLoanCanOnlyBeReturnedOnce() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);
        giveBack(item, ReturnCondition.GOOD, "");

        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> giveBack(item, ReturnCondition.GOOD, ""));
        assertTrue(e.getMessage().contains("already been returned"));
        assertThrows(BusinessRuleException.class, () -> giveBack(item, ReturnCondition.LOST, "lost"));
        assertEquals(1, count("SELECT COUNT(*) FROM returns WHERE item_id = ?", item));
        assertEquals("AVAILABLE", copyStatus(copy));
    }

    @Test
    void aLostLoanCannotBeReturnedLater() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(ana, oneCopy("Dune"), 14);
        giveBack(item, ReturnCondition.LOST, "lost");
        assertThrows(BusinessRuleException.class, () -> giveBack(item, ReturnCondition.GOOD, ""));
    }

    @Test
    void invalidRequestsAreRejected() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);

        assertThrows(ValidationException.class, () -> svc.returnLoan(admin, null));
        assertThrows(ValidationException.class, () -> svc.returnLoan(admin, new ReturnRequest(item, null, null, "")));
        assertThrows(ValidationException.class, () -> giveBack(9999, ReturnCondition.GOOD, ""));
        assertThrows(ValidationException.class, () -> giveBack(item, ReturnCondition.GOOD, "n".repeat(256)));
        assertEquals("BORROWED", copyStatus(copy));
        assertEquals(0, count("SELECT COUNT(*) FROM returns"));
    }

    // ---- permissions
    @Test
    void assistantsMayReturnBooks() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(ana, oneCopy("Dune"), 14);
        assertEquals(1, svc.activeLoans(assistant, "", false, 0, 10).total());
        assertDoesNotThrow(() -> svc.returnLoan(assistant, new ReturnRequest(item, ReturnCondition.GOOD, null, "")));
    }

    @Test
    void sessionWithoutReturnPermissionIsRefused() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Dune");
        long item = lend(ana, copy, 14);
        Session issueOnly = new Session(9, "i", "I", "CUSTOM", EnumSet.of(Permission.CIRCULATION_ISSUE),
                Duration.ofMinutes(5), Instant.now(), false);
        assertThrows(AuthorizationException.class, () -> svc.activeLoans(issueOnly, "", false, 0, 10));
        assertThrows(AuthorizationException.class,
                () -> svc.returnLoan(issueOnly, new ReturnRequest(item, ReturnCondition.GOOD, null, "")));
        assertEquals("BORROWED", copyStatus(copy));
    }
}
