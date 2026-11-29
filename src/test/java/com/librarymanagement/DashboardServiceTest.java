package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.DashboardRepository;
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
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.CirculationService.ReturnRequest;
import com.librarymanagement.services.DashboardService;
import com.librarymanagement.services.DashboardService.DashboardData;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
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

class DashboardServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    DashboardService dashboard;
    CirculationService circulation;
    StudentService students;
    BookService books;
    Session admin;
    Session librarian;
    Session assistant;
    int studentCounter;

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
            users.insert(c, "lib", hasher.hash(PW.toCharArray()), "Lia Librarian", 2);
            users.insert(c, "asst", hasher.hash(PW.toCharArray()), "Asst One", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        librarian = auth.login("lib", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        students = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        books = new BookService(db, new BookRepository(), audit, clock);
        circulation = new CirculationService(db, new CirculationRepository(), new StudentRepository(),
                new SettingsRepository(), audit, clock);
        dashboard = new DashboardService(db, new DashboardRepository(), clock);
    }

    // ---- helpers
    long student(String first, String last) {
        studentCounter++;
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "S" + studentCounter, ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    long lend(Session by, long studentId, long copyId, int dueInDays) {
        circulation.issue(by, new IssueRequest(studentId, List.of(copyId), TODAY.plusDays(dueInDays)));
        return itemOf(copyId);
    }

    /** Records a loan directly as if issued earlier (issued by the administrator, user 1). */
    long lendRaw(long studentId, long copyId, String issueDate, String dueDate) {
        return db.inTransaction(c -> {
            long txId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO transactions(student_id, issued_by, issue_date) VALUES(?, 1, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, studentId);
                ps.setString(2, issueDate);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); txId = k.getLong(1); }
            }
            long itemId;
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO transaction_items(transaction_id, copy_id, due_date) VALUES(?, ?, ?)", Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, txId);
                ps.setLong(2, copyId);
                ps.setString(3, dueDate);
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) { k.next(); itemId = k.getLong(1); }
            }
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE book_copies SET status = 'BORROWED' WHERE id = " + copyId);
            }
            return itemId;
        });
    }

    long itemOf(long copyId) {
        return db.inTransactionless(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM transaction_items WHERE copy_id = ? ORDER BY id DESC LIMIT 1")) {
                ps.setLong(1, copyId);
                try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getLong(1); }
            }
        });
    }

    void giveBack(Session by, long itemId, ReturnCondition condition, String notes) {
        circulation.returnLoan(by, new ReturnRequest(itemId, condition, null, notes));
    }

    void sql(String sql) {
        db.inTransaction(c -> {
            try (Statement st = c.createStatement()) { st.execute(sql); }
            return null;
        });
    }

    DashboardData load(Session who) {
        return dashboard.load(who);
    }

    // ---- statistics
    @Test
    void emptyLibraryShowsZeroStatisticsAndEmptyLists() {
        DashboardData d = load(admin);
        assertEquals(0, d.stats().totalBooks());
        assertEquals(0, d.stats().availableCopies());
        assertEquals(0, d.stats().students());
        assertEquals(0, d.stats().currentlyIssued());
        assertEquals(0, d.stats().overdue());
        assertEquals(0, d.stats().damaged());
        assertTrue(d.recentIssues().isEmpty());
        assertTrue(d.recentReturns().isEmpty());
        assertEquals(0, d.overdue().loans());
        assertEquals(0, d.dueSoon().loans());
    }

    @Test
    void statisticsAreCountedFromTheData() {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        student("Cy", "Dela");
        long onLoan = oneCopy("On loan");
        long overdueCopy = oneCopy("Overdue");
        long damagedCopy = oneCopy("Damaged");
        oneCopy("Free one");
        long archivedBook = books.create(admin, new BookInput("", "Archived", "Author", "", null, null, ""), 2);
        books.setArchived(admin, archivedBook, true);

        lend(admin, ana, onLoan, 10);
        lendRaw(ben, overdueCopy, "2026-11-01", "2026-11-10");
        sql("UPDATE book_copies SET status = 'DAMAGED' WHERE id = " + damagedCopy);

        DashboardService.Stats s = load(admin).stats();
        assertEquals(4, s.totalBooks(), "archived books are not counted");
        assertEquals(1, s.availableCopies(), "only the free copy of an active book");
        assertEquals(3, s.students());
        assertEquals(2, s.currentlyIssued());
        assertEquals(1, s.overdue());
        assertEquals(1, s.damaged());
    }

    @Test
    void statisticsFollowIssuesReturnsAndReversals() {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Book");
        assertEquals(1, load(admin).stats().availableCopies());

        long item = lend(admin, ana, copy, 7);
        assertEquals(0, load(admin).stats().availableCopies());
        assertEquals(1, load(admin).stats().currentlyIssued());

        giveBack(admin, item, ReturnCondition.DAMAGED, "Water damage");
        DashboardService.Stats afterReturn = load(admin).stats();
        assertEquals(0, afterReturn.currentlyIssued());
        assertEquals(0, afterReturn.availableCopies());
        assertEquals(1, afterReturn.damaged());

        sql("UPDATE book_copies SET status = 'AVAILABLE' WHERE id = " + copy);
        long again = lend(admin, ana, copy, 7);
        sql("UPDATE transaction_items SET status = 'REVERSED' WHERE id = " + again);
        sql("UPDATE book_copies SET status = 'AVAILABLE' WHERE id = " + copy);
        assertEquals(0, load(admin).stats().currentlyIssued(), "a reversed loan is not on loan");
        assertEquals(1, load(admin).stats().availableCopies());
    }

    // ---- overdue and due soon
    @Test
    void overdueSummaryCountsEverythingButListsOnlyTheFirstFive() {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        for (int i = 1; i <= 7; i++) {
            lendRaw(i % 2 == 0 ? ben : ana, oneCopy("Late " + i), "2026-10-01", "2026-11-" + String.format("%02d", i + 1));
        }
        lend(admin, student("Cy", "Dela"), oneCopy("On time"), 10);

        DashboardService.OverdueSummary o = load(admin).overdue();
        assertEquals(7, o.loans());
        assertEquals(2, o.students());
        assertEquals(DashboardService.LIST_SIZE, o.items().size());
        assertEquals(21, o.oldestDaysOverdue(), "due 2026-11-02, today 2026-11-23");
        assertEquals("Late 1", o.items().get(0).bookTitle(), "longest overdue first");
        assertEquals(21, o.items().get(0).daysOverdue());
        assertEquals("Reyes, Ana M.", o.items().get(0).studentName());
        assertEquals(7, load(admin).stats().overdue());
    }

    @Test
    void dueSoonCoversTodayThroughSevenDaysAhead() {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        lendRaw(ana, oneCopy("Due today"), "2026-11-10", "2026-11-23");
        lendRaw(ana, oneCopy("Due in 7"), "2026-11-10", "2026-11-30");
        lendRaw(ben, oneCopy("Due in 8"), "2026-11-10", "2026-12-01");
        lendRaw(ben, oneCopy("Late"), "2026-11-01", "2026-11-20");

        DashboardService.DueSoon due = load(admin).dueSoon();
        assertEquals(2, due.loans());
        assertEquals(DashboardService.DUE_SOON_DAYS, due.windowDays());
        assertEquals(List.of("Due today", "Due in 7"), due.items().stream().map(DashboardService.DueLine::bookTitle).toList());
        assertEquals(0, due.items().get(0).daysLeft());
        assertEquals(7, due.items().get(1).daysLeft());
    }

    // ---- recent transactions
    @Test
    void recentBorrowsAndReturnsAreNewestFirstAndSkipReversedLoans() {
        long ana = student("Ana", "Reyes");
        long first = lendRaw(ana, oneCopy("First"), "2026-11-01", "2026-11-15");
        giveBack(admin, first, ReturnCondition.MINOR_DAMAGE, "Torn cover");
        long second = lendRaw(ana, oneCopy("Second"), "2026-11-05", "2026-11-19");
        giveBack(admin, second, ReturnCondition.LOST, "Lost on the bus");
        long reversed = lend(admin, ana, oneCopy("By mistake"), 5);
        sql("UPDATE transaction_items SET status = 'REVERSED' WHERE id = " + reversed);
        lend(admin, ana, oneCopy("Newest"), 5);

        DashboardData d = load(admin);
        assertEquals(List.of("Newest", "Second", "First"),
                d.recentIssues().stream().map(DashboardService.LoanLine::bookTitle).toList());
        assertEquals(2, d.recentReturns().size());
        assertEquals("Second", d.recentReturns().get(0).bookTitle());
        assertEquals(ReturnCondition.LOST, d.recentReturns().get(0).condition());
        assertEquals(ReturnCondition.MINOR_DAMAGE, d.recentReturns().get(1).condition());
        assertEquals(TODAY.toString(), d.recentReturns().get(0).date());
        assertFalse(d.ownTransactionsOnly());
    }

    @Test
    void recentListsAreCappedAtFive() {
        long ana = student("Ana", "Reyes");
        for (int i = 0; i < 7; i++) {
            long item = lendRaw(ana, oneCopy("Book " + i), "2026-11-0" + (i + 1), "2026-11-20");
            giveBack(admin, item, ReturnCondition.GOOD, "");
        }
        DashboardData d = load(admin);
        assertEquals(5, d.recentIssues().size());
        assertEquals(5, d.recentReturns().size());
    }

    // ---- what each role sees
    @Test
    void assistantSeesOnlyOwnTransactionsAndOwnActivity() {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long mine = lend(assistant, ana, oneCopy("Mine"), 7);
        lend(admin, ben, oneCopy("Admin's"), 7);
        giveBack(assistant, mine, ReturnCondition.GOOD, "");

        DashboardData d = load(assistant);
        assertTrue(d.ownTransactionsOnly());
        assertEquals(List.of("Mine"), d.recentIssues().stream().map(DashboardService.LoanLine::bookTitle).toList());
        assertEquals(List.of("Mine"), d.recentReturns().stream().map(DashboardService.ReturnLine::bookTitle).toList());
        // overdue and due-soon are circulation work, so an assistant (who can take returns) sees all open loans,
        // including the administrator's (the assistant's own loan has been returned)
        assertEquals(1, d.dueSoon().loans());
        // statistics are library-wide
        assertEquals(2, d.stats().students());
        // activity is limited to their own actions
        assertTrue(d.ownActivityOnly());
        assertFalse(d.activity().isEmpty());
        assertTrue(d.activity().stream().allMatch(a -> a.user().equals("Asst One")));
    }

    @Test
    void librarySeesEveryoneTransactionsButOnlyOwnActivity() {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("Admin's"), 7);
        lend(librarian, ana, oneCopy("Librarian's"), 7);

        DashboardData d = load(librarian);
        assertFalse(d.ownTransactionsOnly());
        assertEquals(2, d.recentIssues().size());
        assertTrue(d.ownActivityOnly(), "librarians do not have audit access");
        assertTrue(d.activity().stream().allMatch(a -> a.user().equals("Lia Librarian")));
    }

    @Test
    void administratorSeesAllActivityWithoutSignInNoise() {
        long ana = student("Ana", "Reyes");
        lend(librarian, ana, oneCopy("Book"), 7);

        DashboardData d = load(admin);
        assertFalse(d.ownActivityOnly());
        assertTrue(d.activity().size() <= DashboardService.ACTIVITY_SIZE);
        assertTrue(d.activity().stream().anyMatch(a -> a.action().equals("Issued books") && a.user().equals("Lia Librarian")));
        assertTrue(d.activity().stream().noneMatch(a -> a.action().equals("Signed in")));
        assertEquals("Issued books", d.activity().get(0).action(), "newest first");
        assertTrue(d.activity().get(0).details().contains("student="));
    }

    @Test
    void sessionWithOnlyDashboardPermissionGetsStatisticsAndNothingElse() {
        Session minimal = new Session(50, "m", "Minimal", "ASSISTANT", EnumSet.of(Permission.DASHBOARD_VIEW),
                Duration.ofMinutes(15), Instant.now(), false);
        DashboardData d = load(minimal);
        assertNotNull(d.stats());
        assertNull(d.recentIssues());
        assertNull(d.recentReturns());
        assertNull(d.overdue());
        assertNull(d.dueSoon());
        assertTrue(d.ownActivityOnly());
    }

    @Test
    void sessionWithoutDashboardPermissionIsRefused() {
        Session nobody = new Session(51, "x", "X", "ASSISTANT", EnumSet.noneOf(Permission.class),
                Duration.ofMinutes(15), Instant.now(), false);
        assertThrows(AuthorizationException.class, () -> dashboard.load(nobody));
    }

    @Test
    void longActivityDetailsAreShortened() {
        sql("INSERT INTO audit_logs(user_id, action, details) VALUES(1, 'STUDENT_UPDATED', '" + "x".repeat(300) + "')");
        DashboardData d = load(admin);
        String details = d.activity().get(0).details();
        assertTrue(details.length() <= 90);
        assertTrue(details.endsWith("..."));
    }

    @Test
    void unknownAuditActionsGetReadableNames() {
        sql("INSERT INTO audit_logs(user_id, action) VALUES(1, 'SOMETHING_NEW')");
        assertEquals("Something new", load(admin).activity().get(0).action());
    }
}
