package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.ReportRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.TransactionRepository;
import com.librarymanagement.database.repositories.UserRepository;
import com.librarymanagement.reports.ReportDocument;
import com.librarymanagement.security.AuthorizationException;
import com.librarymanagement.security.PasswordHasher;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.BookService;
import com.librarymanagement.services.BookService.BookInput;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.CirculationService.ReturnRequest;
import com.librarymanagement.services.ReportService;
import com.librarymanagement.services.ReportService.Format;
import com.librarymanagement.services.ReportService.Request;
import com.librarymanagement.services.ReportType;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
import com.librarymanagement.services.TransactionService;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reports are built from a small, hand-checkable library. Today is 2026-11-23.
 *
 * <pre>
 * Students  Ann Cruz, Ben Diaz, Cy Eve (never borrows)
 * Books     Alpha (2 copies), Beta, Gamma, Delta, Zeta (1 copy each)
 * Loans     Ann  Alpha#1  issued 11-01 due 11-08, returned today in good condition (15 days late)
 *           Ann  Beta     issued today, due 11-30, still out
 *           Ben  Gamma    issued 11-01 due 11-10, still out (13 days overdue)
 *           Ben  Alpha#2  issued 11-10 due 11-20, returned today DAMAGED (3 days late)
 *           Ben  Delta    issued 11-15 due 11-22, returned today LOST (1 day late)
 *           Ann  Zeta     issued today, then reversed (must never count)
 * </pre>
 */
class ReportServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final LocalDate NOV_1 = LocalDate.of(2026, 11, 1);
    static final LocalDate NOV_30 = LocalDate.of(2026, 11, 30);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    AuditRepository audit;
    Clock clock;
    ReportService svc;
    SettingsService settingsSvc;
    CirculationService circulation;
    StudentService students;
    BookService books;
    Session admin;
    Session librarian;
    Session assistant;
    long ann;
    long ben;
    long cy;
    Path defaultFolder;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tmp.resolve("t.db"));
        new MigrationRunner(db).migrate();
        clock = new FixedClock();
        PasswordHasher hasher = new PasswordHasher();
        UserRepository users = new UserRepository();
        audit = new AuditRepository();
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
        settingsSvc = new SettingsService(db, new SettingsRepository(), audit);
        defaultFolder = tmp.resolve("app-reports");
        svc = new ReportService(db, new ReportRepository(), new SettingsRepository(), audit, clock, defaultFolder);
        populate();
    }

    void populate() {
        ann = student("Ann", "Cruz");
        ben = student("Ben", "Diaz");
        cy = student("Cy", "Eve");
        long alpha = books.create(admin, new BookInput("", "Alpha", "Author A", "", null, null, ""), 2);
        long alpha1 = books.copies(admin, alpha).get(0).id();
        long alpha2 = books.copies(admin, alpha).get(1).id();
        long beta = oneCopy("Beta");
        long gamma = oneCopy("Gamma");
        long delta = oneCopy("Delta");
        long zeta = oneCopy("Zeta");

        giveBack(lendRaw(ann, alpha1, "2026-11-01", "2026-11-08"), ReturnCondition.GOOD);
        circulation.issue(admin, new IssueRequest(ann, List.of(beta), TODAY.plusDays(7)));
        lendRaw(ben, gamma, "2026-11-01", "2026-11-10");
        giveBack(lendRaw(ben, alpha2, "2026-11-10", "2026-11-20"), ReturnCondition.DAMAGED);
        giveBack(lendRaw(ben, delta, "2026-11-15", "2026-11-22"), ReturnCondition.LOST);

        circulation.issue(admin, new IssueRequest(ann, List.of(zeta), TODAY.plusDays(7)));
        new TransactionService(db, new TransactionRepository(), new CirculationRepository(), audit, clock)
                .reverse(admin, itemOf(zeta), "Entered by mistake");
    }

    // ---- helpers
    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    void giveBack(long itemId, ReturnCondition condition) {
        // damaged and lost returns must say what happened
        String notes = condition == ReturnCondition.GOOD ? "" : "Cover torn, pages missing.";
        circulation.returnLoan(admin, new ReturnRequest(itemId, condition, null, notes));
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

    ReportDocument report(ReportType type) {
        return svc.generate(admin, Request.of(type));
    }

    ReportDocument november(ReportType type) {
        return svc.generate(admin, Request.ofRange(type, NOV_1, NOV_30));
    }

    static String stat(ReportDocument d, String label) {
        return d.summary().stream().filter(s -> s.label().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError("No summary figure \"" + label + "\" in " + d.summary())).value();
    }

    static List<String> columnTitles(ReportDocument d) {
        return d.columns().stream().map(ReportDocument.Column::title).toList();
    }

    long auditCount(String action) {
        return Long.parseLong(text("SELECT COUNT(*) FROM audit_logs WHERE action = ?", action));
    }

    // ------------------------------------------------------------------ inventory

    @Test
    void inventoryListsEveryTitleWithItsCopyCounts() {
        ReportDocument d = report(ReportType.INVENTORY_COMPLETE);
        assertEquals(5, d.rowCount());
        assertEquals("Alpha", d.rows().get(0).get(0));
        assertEquals("2", d.rows().get(0).get(4));            // copies
        assertEquals("1", d.rows().get(0).get(5));            // available
        assertEquals("1", d.rows().get(0).get(7));            // damaged
        assertEquals("5", stat(d, "Titles"));
        assertEquals("6", stat(d, "Copies"));
        assertEquals("2", stat(d, "Available"));
        assertEquals("2", stat(d, "Borrowed"));
        assertEquals("1", stat(d, "Damaged"));
        assertEquals("1", stat(d, "Lost"));
        assertEquals("As of " + DisplayFormats.date(TODAY), d.period());
        assertEquals(d.columns().size(), d.rows().get(0).size());
    }

    @Test
    void availableBorrowedDamagedAndLostReportsAgreeWithTheShelf() {
        ReportDocument available = report(ReportType.INVENTORY_AVAILABLE);
        assertEquals("2", stat(available, "Available copies"));
        assertEquals(List.of("Alpha", "Zeta"), available.rows().stream().map(r -> r.get(1)).toList());

        ReportDocument borrowed = report(ReportType.INVENTORY_BORROWED);
        assertEquals("2", stat(borrowed, "Copies on loan"));
        assertEquals("1", stat(borrowed, "Overdue"));
        assertEquals("2", stat(borrowed, "Students"));
        List<String> statuses = borrowed.rows().stream().map(r -> r.get(6)).toList();
        assertTrue(statuses.contains("Overdue") && statuses.contains("On loan"), statuses.toString());

        ReportDocument damaged = report(ReportType.INVENTORY_DAMAGED);
        assertEquals(1, damaged.rowCount());
        assertEquals("Alpha", damaged.rows().get(0).get(1));

        ReportDocument lost = report(ReportType.INVENTORY_LOST);
        assertEquals(1, lost.rowCount());
        assertEquals("Delta", lost.rows().get(0).get(1));
    }

    @Test
    void byCategoryCountsUncategorizedBooks() {
        ReportDocument d = report(ReportType.INVENTORY_BY_CATEGORY);
        assertEquals(1, d.rowCount());
        assertEquals("Uncategorized", d.rows().get(0).get(0));
        assertEquals("5", d.rows().get(0).get(1));
        assertEquals("6", d.rows().get(0).get(2));
        assertEquals("6", stat(d, "Copies"));
    }

    // ------------------------------------------------------------------ circulation

    @Test
    void dailyReportFillsEveryDayAndCountsFromTheLedger() {
        ReportDocument d = november(ReportType.CIRCULATION_DAILY);
        assertEquals(30, d.rowCount());
        assertEquals("5", stat(d, "Books issued"));          // the reversed Zeta loan is not counted
        assertEquals("3", stat(d, "Books returned"));
        assertEquals("1", stat(d, "Books lost"));
        assertTrue(stat(d, "Busiest day").endsWith("(2 books)"), stat(d, "Busiest day"));
        // a day with nothing on it is still listed, as zeros
        assertEquals(List.of("0", "0", "0", "0"), d.rows().get(1).subList(1, 5));
    }

    @Test
    void monthlyReportCoversEachMonthOfThePeriodEvenWhenQuiet() {
        ReportDocument d = svc.generate(admin, Request.ofRange(ReportType.CIRCULATION_MONTHLY,
                LocalDate.of(2026, 10, 15), LocalDate.of(2026, 12, 10)));
        assertEquals(3, d.rowCount());
        assertEquals("October 2026", d.rows().get(0).get(0));
        assertEquals("0", d.rows().get(0).get(2));
        assertEquals("November 2026", d.rows().get(1).get(0));
        assertEquals("5", d.rows().get(1).get(2));
        assertEquals("December 2026", d.rows().get(2).get(0));
        assertEquals("2", stat(d, "Different borrowers"));
    }

    @Test
    void returnsReportShowsLateDaysAndConditions() {
        ReportDocument d = november(ReportType.CIRCULATION_RETURNS);
        assertEquals(3, d.rowCount());
        assertEquals("3", stat(d, "Returns recorded"));
        assertEquals("3", stat(d, "Returned late"));
        assertEquals("1", stat(d, "Returned damaged"));
        assertEquals("1", stat(d, "Marked lost"));
        int lateColumn = columnTitles(d).indexOf("Days late");
        assertTrue(lateColumn >= 0);
        List<Integer> late = d.rows().stream().map(r -> Integer.parseInt(r.get(lateColumn))).sorted().toList();
        assertEquals(List.of(1, 3, 15), late);
    }

    @Test
    void mostAndLeastBorrowedRankTitles() {
        ReportDocument most = november(ReportType.CIRCULATION_MOST_BORROWED);
        assertEquals("1", most.rows().get(0).get(0));
        assertEquals("Alpha", most.rows().get(0).get(1));
        assertEquals("2", most.rows().get(0).get(4));         // times borrowed
        assertEquals("5", stat(most, "Books borrowed"));
        assertEquals("4", stat(most, "Titles borrowed"));
        assertEquals("2", stat(most, "Different borrowers"));

        ReportDocument least = november(ReportType.CIRCULATION_LEAST_BORROWED);
        assertEquals("Zeta", least.rows().get(0).get(1));     // never borrowed comes first
        assertEquals("0", least.rows().get(0).get(4));
        assertEquals("1", stat(least, "Titles never borrowed"));
    }

    @Test
    void aReversedLoanNeverCountsAnywhere() {
        ReportDocument most = november(ReportType.CIRCULATION_MOST_BORROWED);
        assertTrue(most.rows().stream().noneMatch(r -> r.get(1).equals("Zeta")));
        ReportDocument history = svc.generate(admin, new Request(ReportType.STUDENTS_HISTORY, NOV_1, NOV_30, ann));
        assertTrue(history.rows().stream().noneMatch(r -> r.get(1).equals("Zeta")), history.rows().toString());
    }

    // ------------------------------------------------------------------ students

    @Test
    void registeredStudentsReportListsEveryoneWithoutContactDetails() {
        ReportDocument d = report(ReportType.STUDENTS_REGISTERED);
        assertEquals(3, d.rowCount());
        assertEquals("3", stat(d, "Students"));
        assertEquals("3", stat(d, "Active"));
        assertEquals("Cruz, Ann M.", d.rows().get(0).get(1));
        assertTrue(columnTitles(d).stream().noneMatch(t -> t.toLowerCase().contains("contact")));
    }

    @Test
    void studentHistoryShowsOnlyThatStudentWithEachLoanStatus() {
        ReportDocument d = svc.generate(admin, new Request(ReportType.STUDENTS_HISTORY, NOV_1, NOV_30, ann));
        assertEquals(2, d.rowCount());
        assertTrue(d.subject().startsWith("Cruz, Ann M."), d.subject());
        assertEquals("2", stat(d, "Books borrowed"));
        assertEquals("1", stat(d, "Returned"));
        assertEquals("1", stat(d, "On loan now"));
        assertEquals("0", stat(d, "Overdue now"));
        List<String> statuses = d.rows().stream().map(r -> r.get(5)).toList();
        assertTrue(statuses.contains("Returned") && statuses.contains("On loan"), statuses.toString());

        ReportDocument none = svc.generate(admin, new Request(ReportType.STUDENTS_HISTORY, NOV_1, NOV_30, cy));
        assertEquals(0, none.rowCount());
    }

    @Test
    void mostActiveBorrowersAreRankedByBooksBorrowed() {
        ReportDocument d = november(ReportType.STUDENTS_MOST_ACTIVE);
        assertEquals(2, d.rowCount());
        assertEquals("Diaz, Ben M.", d.rows().get(0).get(2));
        assertEquals("3", d.rows().get(0).get(5));
        assertEquals("Cruz, Ann M.", d.rows().get(1).get(2));
        assertEquals("2", d.rows().get(1).get(5));
    }

    // ------------------------------------------------------------------ overdue

    @Test
    void overdueReportsListOnlyBooksStillOutPastTheirDueDate() {
        ReportDocument overdue = report(ReportType.OVERDUE_CURRENT);
        assertEquals(1, overdue.rowCount());
        assertEquals("Diaz, Ben M.", overdue.rows().get(0).get(1));
        assertEquals("Gamma", overdue.rows().get(0).get(2));
        assertEquals("13", overdue.rows().get(0).get(6));
        assertEquals("13", stat(overdue, "Longest overdue (days)"));
        assertTrue(overdue.note().contains("No fines"));

        ReportDocument people = report(ReportType.STUDENTS_OVERDUE);
        assertEquals(1, people.rowCount());
        assertEquals("1", stat(people, "Overdue books"));
        assertEquals("13", people.rows().get(0).get(6));

        ReportDocument duration = report(ReportType.OVERDUE_DURATION);
        assertEquals(5, duration.rowCount());
        assertEquals(List.of("0", "1", "0", "0", "0"), duration.rows().stream().map(r -> r.get(1)).toList());
        assertEquals("1", stat(duration, "Students"));
    }

    @Test
    void overdueReportsAreEmptyWhenNothingIsLate() {
        db.inTransaction(c -> {
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE transaction_items SET due_date = '2026-12-31' WHERE status = 'ACTIVE'");
            }
            return null;
        });
        assertEquals(0, report(ReportType.OVERDUE_CURRENT).rowCount());
        assertEquals("0", stat(report(ReportType.OVERDUE_CURRENT), "Average overdue (days)"));
        assertEquals(0, report(ReportType.STUDENTS_OVERDUE).rowCount());
    }

    // ------------------------------------------------------------------ every report

    @Test
    void everyReportBuildsAWellFormedDocument() {
        for (ReportType type : ReportType.values()) {
            ReportDocument d = svc.generate(admin, new Request(type, NOV_1, NOV_30, ann));
            assertEquals(type.title(), d.title(), type.name());
            assertEquals("Admin", d.generatedBy(), type.name());
            assertFalse(d.libraryName().isBlank(), type.name());
            assertFalse(d.columns().isEmpty(), type.name());
            assertFalse(d.summary().isEmpty(), type.name());
            for (List<String> row : d.rows()) {
                assertEquals(d.columns().size(), row.size(), type.name() + " row " + row);
                for (String cell : row) assertTrue(cell != null, type.name());
            }
            assertEquals(type.usesStudent(), !d.subject().isBlank(), type.name());
            assertEquals(type.usesRange(), d.period().contains(" to "), type.name());
        }
    }

    @Test
    void everyReportBelongsToAGroupAndTheOverdueStudentsReportToTwo() {
        for (ReportType type : ReportType.values()) {
            assertTrue(Stream.of(ReportType.Group.values()).anyMatch(type::isIn), type.name());
        }
        assertTrue(ReportType.STUDENTS_OVERDUE.isIn(ReportType.Group.STUDENTS));
        assertTrue(ReportType.STUDENTS_OVERDUE.isIn(ReportType.Group.OVERDUE));
        assertFalse(ReportType.OVERDUE_CURRENT.isIn(ReportType.Group.STUDENTS));
        assertTrue(ReportType.in(ReportType.Group.OVERDUE).contains(ReportType.OVERDUE_CURRENT));
        assertEquals(17, ReportType.values().length);
    }

    // ------------------------------------------------------------------ permissions and validation

    @Test
    void librarianCanGenerateButAssistantCannot() {
        assertDoesNotThrow(() -> svc.generate(librarian, Request.of(ReportType.INVENTORY_COMPLETE)));
        assertThrows(AuthorizationException.class, () -> svc.generate(assistant, Request.of(ReportType.INVENTORY_COMPLETE)));
        ReportDocument d = svc.generate(admin, Request.of(ReportType.INVENTORY_COMPLETE));
        assertThrows(AuthorizationException.class, () -> svc.export(assistant, d, Format.CSV, tmp.resolve("x.csv")));
        assertThrows(AuthorizationException.class, () -> svc.defaultFolder(assistant));
        assertFalse(Files.exists(tmp.resolve("x.csv")));
    }

    @Test
    void rangesAreValidated() {
        ReportType type = ReportType.CIRCULATION_RETURNS;
        assertThrows(ValidationException.class, () -> svc.generate(admin, Request.of(type)));
        assertThrows(ValidationException.class, () -> svc.generate(admin, Request.ofRange(type, NOV_1, null)));
        assertThrows(ValidationException.class, () -> svc.generate(admin, Request.ofRange(type, NOV_30, NOV_1)));
        assertThrows(ValidationException.class, () ->
                svc.generate(admin, Request.ofRange(type, NOV_1, NOV_1.plusDays(ReportService.MAX_RANGE_DAYS))));
        assertDoesNotThrow(() ->
                svc.generate(admin, Request.ofRange(type, NOV_1, NOV_1.plusDays(ReportService.MAX_RANGE_DAYS - 1))));
        assertDoesNotThrow(() -> svc.generate(admin, Request.ofRange(type, NOV_1, NOV_1)));
        assertThrows(ValidationException.class, () -> svc.generate(admin, new Request(null, NOV_1, NOV_30, null)));
    }

    @Test
    void dailyReportIsLimitedToAYearButMonthlyIsNot() {
        LocalDate last = NOV_1.plusDays(ReportService.MAX_DAILY_DAYS - 1);
        assertDoesNotThrow(() -> svc.generate(admin, Request.ofRange(ReportType.CIRCULATION_DAILY, NOV_1, last)));
        assertThrows(ValidationException.class, () ->
                svc.generate(admin, Request.ofRange(ReportType.CIRCULATION_DAILY, NOV_1, last.plusDays(1))));
        assertDoesNotThrow(() ->
                svc.generate(admin, Request.ofRange(ReportType.CIRCULATION_MONTHLY, NOV_1, last.plusDays(1))));
    }

    @Test
    void studentHistoryNeedsAKnownStudent() {
        assertThrows(ValidationException.class, () ->
                svc.generate(admin, Request.ofRange(ReportType.STUDENTS_HISTORY, NOV_1, NOV_30)));
        assertThrows(ValidationException.class, () ->
                svc.generate(admin, new Request(ReportType.STUDENTS_HISTORY, NOV_1, NOV_30, 999_999L)));
    }

    @Test
    void reportsUseTheLibraryNameFromSettings() {
        Settings s = settingsSvc.load(admin);
        settingsSvc.save(admin, with(s, "St. Mary's Library", s.reportDirectory()));
        assertEquals("St. Mary's Library", report(ReportType.INVENTORY_COMPLETE).libraryName());
    }

    static Settings with(Settings s, String name, String reportDirectory) {
        return new Settings(name, s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(), s.maxLoanDays(),
                s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(), s.studentIdFormat(),
                s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat(),
                s.notifyDueSoon(), s.dueSoonDays(), s.notifyOverdue(), s.notifyLoanEvents(), s.notifyBackup(),
                s.notifyAdminEvents(), s.autoBackup(), s.backupSchedule(), s.backupRetention(), s.backupDirectory(),
                reportDirectory);
    }

    // ------------------------------------------------------------------ saving

    @Test
    void generatingAndExportingAreBothWrittenToTheAuditLog() {
        ReportDocument d = report(ReportType.OVERDUE_CURRENT);
        assertEquals(1, auditCount("REPORT_GENERATED"));
        assertEquals(0, auditCount("REPORT_EXPORTED"));
        Path saved = svc.export(admin, d, Format.CSV, tmp.resolve("overdue.csv"));
        assertEquals(1, auditCount("REPORT_EXPORTED"));
        String details = text("SELECT details FROM audit_logs WHERE action = 'REPORT_EXPORTED'");
        assertTrue(details.contains("CSV") && details.contains(saved.getFileName().toString()), details);
        assertFalse(details.contains(PW));
    }

    @Test
    void csvExportHoldsTheSameRowsAsTheReport() throws Exception {
        ReportDocument d = report(ReportType.INVENTORY_COMPLETE);
        Path saved = svc.export(admin, d, Format.CSV, tmp.resolve("inventory.csv"));
        byte[] bytes = Files.readAllBytes(saved);
        assertEquals(0xEF, bytes[0] & 0xFF);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(text.contains("Alpha") && text.contains("Zeta"));
        long lines = text.split("\r\n", -1).length - 1;
        assertTrue(lines >= d.rowCount() + 1, "lines=" + lines);
        assertNoLeftovers();
    }

    @Test
    void pdfExportIsARealPdf() throws Exception {
        ReportDocument d = report(ReportType.INVENTORY_COMPLETE);
        Path saved = svc.export(admin, d, Format.PDF, tmp.resolve("inventory.pdf"));
        byte[] bytes = Files.readAllBytes(saved);
        assertEquals("%PDF", new String(bytes, 0, 4, StandardCharsets.US_ASCII));
        assertTrue(bytes.length > 1000);
        assertNoLeftovers();
    }

    @Test
    void theRightExtensionIsAddedWhenMissingAndAnOldFileIsReplaced() throws Exception {
        ReportDocument d = report(ReportType.INVENTORY_COMPLETE);
        Path first = svc.export(admin, d, Format.CSV, tmp.resolve("report"));
        assertEquals("report.csv", first.getFileName().toString());
        assertTrue(Files.exists(first));
        Files.writeString(first, "old");
        svc.export(admin, d, Format.CSV, first);
        assertTrue(Files.size(first) > 3);
        Path upper = svc.export(admin, d, Format.PDF, tmp.resolve("Report.PDF"));
        assertEquals("Report.PDF", upper.getFileName().toString());
        assertNoLeftovers();
    }

    @Test
    void aFailedSaveReportsAFriendlyErrorAndLeavesNothingBehind() {
        ReportDocument d = report(ReportType.INVENTORY_COMPLETE);
        Path missing = tmp.resolve("no-such-folder").resolve("x.csv");
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> svc.export(admin, d, Format.CSV, missing));
        assertTrue(e.getMessage().contains("could not be saved"), e.getMessage());
        assertFalse(Files.exists(missing));
        assertEquals(0, auditCount("REPORT_EXPORTED"));
    }

    @Test
    void fileNamesAreSafeAndStampedWithTheTime() {
        ReportDocument d = report(ReportType.OVERDUE_DURATION);
        String name = svc.suggestedFileName(d, Format.PDF);
        assertTrue(name.matches("overdue-duration-summary-\\d{8}-\\d{6}\\.pdf"), name);
        assertTrue(svc.suggestedFileName(d, Format.CSV).endsWith(".csv"));
    }

    @Test
    void theSaveFolderIsTheChosenOneWhenItWorksOtherwiseTheApplicationFolder() throws Exception {
        assertEquals(defaultFolder.toAbsolutePath().normalize(), svc.defaultFolder(admin));
        assertTrue(Files.isDirectory(defaultFolder));

        Path custom = Files.createDirectory(tmp.resolve("my-reports"));
        Settings s = settingsSvc.load(admin);
        settingsSvc.save(admin, with(s, s.libraryName(), custom.toString()));
        assertEquals(custom.toAbsolutePath().normalize(), svc.defaultFolder(librarian));

        Files.delete(custom);                                   // the chosen folder disappears: fall back quietly
        assertEquals(defaultFolder.toAbsolutePath().normalize(), svc.defaultFolder(admin));
    }

    void assertNoLeftovers() throws Exception {
        try (Stream<Path> files = Files.list(tmp)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".partial")));
        }
    }
}
