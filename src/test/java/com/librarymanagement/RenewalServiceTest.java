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
import com.librarymanagement.services.CirculationService.RenewalReceipt;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.CirculationService.ReturnRequest;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.SettingsService.Settings;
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

class RenewalServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    CirculationService circulation;
    SettingsService settings;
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
            users.insert(c, "asst", hasher.hash(PW.toCharArray()), "Asst One", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        students = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        books = new BookService(db, new BookRepository(), audit, clock);
        circulation = new CirculationService(db, new CirculationRepository(), new StudentRepository(),
                new SettingsRepository(), audit, clock);
        settings = new SettingsService(db, new SettingsRepository(), audit);
    }

    // ---- helpers
    void configure(boolean renewals, int maxRenewals, int defaultDays, int maxDays) {
        Settings s = settings.load(admin);
        settings.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), defaultDays, maxDays,
                renewals, maxRenewals, s.blockWhenOverdue(), s.damagedToMaintenance(), s.studentIdFormat(),
                s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat()));
    }

    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    /** Issues today with the given due date and returns the loan item id. */
    long lend(long studentId, long copyId, int dueInDays) {
        circulation.issue(admin, new IssueRequest(studentId, List.of(copyId), TODAY.plusDays(dueInDays)));
        return itemOf(copyId);
    }

    long lendRaw(long studentId, long copyId, String issueDate, String dueDate) {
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

    long itemOf(long copyId) {
        return Long.parseLong(text("SELECT id FROM transaction_items WHERE copy_id = ? ORDER BY id DESC LIMIT 1", copyId));
    }

    String text(String sql, Object... args) {
        return db.inTransactionless(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
            }
        });
    }

    ActiveLoan loan(long itemId) {
        return circulation.activeLoans(admin, "", false, 0, 100).items().stream()
                .filter(l -> l.itemId() == itemId).findFirst().orElseThrow();
    }

    // ---- allowed renewals
    @Test
    void renewalAddsTheDefaultPeriodToTheCurrentDueDate() {
        configure(true, 1, 14, 60);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        assertTrue(loan(item).canRenew());
        assertEquals(0, loan(item).renewals());

        RenewalReceipt r = circulation.renew(admin, item);

        assertEquals(TODAY.plusDays(7).toString(), r.oldDueDate());
        assertEquals(TODAY.plusDays(21).toString(), r.newDueDate());
        assertEquals(1, r.renewalsUsed());
        assertEquals(1, r.renewalsAllowed());
        assertEquals("Book", r.bookTitle());
        assertEquals("Reyes, Ana M.", r.studentName());
        assertEquals(TODAY.plusDays(21).toString(), text("SELECT due_date FROM transaction_items WHERE id = ?", item));
        assertEquals("1", text("SELECT renewal_count FROM transaction_items WHERE id = ?", item));
        assertEquals("ACTIVE", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals("BORROWED", text("SELECT bc.status FROM book_copies bc JOIN transaction_items ti ON ti.copy_id = bc.id WHERE ti.id = ?", item));
    }

    @Test
    void renewalIsAuditedWithOldAndNewDueDate() {
        configure(true, 1, 14, 60);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        circulation.renew(admin, item);
        assertEquals("1", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'LOAN_RENEWED' AND entity_id = ?", String.valueOf(item)));
        assertEquals(TODAY.plusDays(7).toString(), text("SELECT old_value FROM audit_logs WHERE action = 'LOAN_RENEWED'"));
        assertEquals(TODAY.plusDays(21).toString(), text("SELECT new_value FROM audit_logs WHERE action = 'LOAN_RENEWED'"));
        assertTrue(text("SELECT details FROM audit_logs WHERE action = 'LOAN_RENEWED'").contains("renewal=1 of 1"));
    }

    @Test
    void renewalLimitComesFromSettings() {
        configure(true, 2, 7, 60);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        circulation.renew(admin, item);
        assertEquals(1, loan(item).renewals());
        assertTrue(loan(item).canRenew());
        circulation.renew(admin, item);
        assertEquals(TODAY.plusDays(21).toString(), loan(item).dueDate());

        assertFalse(loan(item).canRenew());
        assertTrue(loan(item).renewalBlocker().contains("renewal limit"), loan(item).renewalBlocker());
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, item));
        assertTrue(e.getMessage().contains("limit"));
        assertEquals("2", text("SELECT renewal_count FROM transaction_items WHERE id = ?", item));
    }

    @Test
    void renewalNeverGoesBeyondTheLongestPeriodFromTheIssueDate() {
        configure(true, 5, 14, 30);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 14);
        circulation.renew(admin, item);
        assertEquals(TODAY.plusDays(28).toString(), loan(item).dueDate());
        RenewalReceipt capped = circulation.renew(admin, item);
        assertEquals(TODAY.plusDays(30).toString(), capped.newDueDate(), "capped at issue date + 30 days");

        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, item));
        assertTrue(e.getMessage().contains("longest allowed period"), e.getMessage());
        assertEquals("2", text("SELECT renewal_count FROM transaction_items WHERE id = ?", item));
    }

    @Test
    void anAssistantWhoCanTakeReturnsMayRenew() {
        configure(true, 1, 14, 60);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        circulation.renew(assistant, item);
        assertEquals("2", text("SELECT user_id FROM audit_logs WHERE action = 'LOAN_RENEWED'"));
    }

    @Test
    void aRenewedLoanIsReturnedAgainstTheNewDueDate() {
        configure(true, 1, 7, 60);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 1);
        circulation.renew(admin, item); // due in 8 days
        var receipt = circulation.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, null, ""));
        assertEquals(0, receipt.daysLate());
    }

    // ---- refused renewals
    @Test
    void renewalsAreOffByDefault() {
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        assertFalse(loan(item).canRenew());
        assertTrue(loan(item).renewalBlocker().contains("turned off"));
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, item));
        assertTrue(e.getMessage().contains("turned off"));
        assertEquals(TODAY.plusDays(7).toString(), text("SELECT due_date FROM transaction_items WHERE id = ?", item));
    }

    @Test
    void overdueLoansCannotBeRenewed() {
        configure(true, 1, 14, 60);
        long item = lendRaw(student("Ana", "Reyes"), oneCopy("Late"), "2026-11-01", "2026-11-10");
        assertFalse(loan(item).canRenew());
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, item));
        assertTrue(e.getMessage().contains("overdue"), e.getMessage());
    }

    @Test
    void aLoanDueTodayCanStillBeRenewed() {
        configure(true, 1, 14, 60);
        long item = lendRaw(student("Ana", "Reyes"), oneCopy("Due today"), "2026-11-10", "2026-11-23");
        assertTrue(loan(item).canRenew());
        assertEquals(TODAY.plusDays(14).toString(), circulation.renew(admin, item).newDueDate());
    }

    @Test
    void inactiveStudentsCannotRenew() {
        configure(true, 1, 14, 60);
        long ana = student("Ana", "Reyes");
        long item = lend(ana, oneCopy("Book"), 7);
        students.setActive(admin, ana, false);
        assertFalse(loan(item).canRenew());
        assertTrue(assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, item)).getMessage().contains("inactive"));
    }

    @Test
    void returnedAndReversedLoansCannotBeRenewed() {
        configure(true, 1, 14, 60);
        long ana = student("Ana", "Reyes");
        long returned = lend(ana, oneCopy("Returned"), 7);
        circulation.returnLoan(admin, new ReturnRequest(returned, ReturnCondition.GOOD, null, ""));
        assertTrue(assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, returned)).getMessage().contains("returned"));

        long reversed = lend(ana, oneCopy("Reversed"), 7);
        db.inTransaction(c -> {
            try (Statement st = c.createStatement()) { st.execute("UPDATE transaction_items SET status = 'REVERSED' WHERE id = " + reversed); }
            return null;
        });
        assertTrue(assertThrows(BusinessRuleException.class, () -> circulation.renew(admin, reversed)).getMessage().contains("reversed"));
    }

    @Test
    void missingLoansAndMissingPermissionAreRefused() {
        configure(true, 1, 14, 60);
        assertThrows(ValidationException.class, () -> circulation.renew(admin, 999_999));
        Session nobody = new Session(60, "x", "X", "ASSISTANT", EnumSet.noneOf(Permission.class),
                Duration.ofMinutes(15), Instant.now(), false);
        long item = lend(student("Ana", "Reyes"), oneCopy("Book"), 7);
        assertThrows(AuthorizationException.class, () -> circulation.renew(nobody, item));
        assertEquals("0", text("SELECT renewal_count FROM transaction_items WHERE id = ?", item));
    }
}
