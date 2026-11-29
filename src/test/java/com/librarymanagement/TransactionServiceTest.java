package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.TransactionRepository;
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
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
import com.librarymanagement.services.TransactionService;
import com.librarymanagement.services.TransactionService.HistoryDetails;
import com.librarymanagement.services.TransactionService.HistoryEntry;
import com.librarymanagement.services.TransactionService.HistoryFilter;
import com.librarymanagement.services.TransactionService.HistorySort;
import com.librarymanagement.services.TransactionService.HistoryStatus;
import com.librarymanagement.services.TransactionService.LoanStatus;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

class TransactionServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    TransactionService svc;
    CirculationService circulation;
    StudentService students;
    BookService books;
    Session admin;
    Session librarian;
    Session assistant;
    Session otherAssistant;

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
            users.insert(c, "asst2", hasher.hash(PW.toCharArray()), "Asst Two", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        librarian = auth.login("lib", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        otherAssistant = auth.login("asst2", PW.toCharArray());
        students = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        books = new BookService(db, new BookRepository(), audit, clock);
        circulation = new CirculationService(db, new CirculationRepository(), new StudentRepository(),
                new SettingsRepository(), audit, clock);
        svc = new TransactionService(db, new TransactionRepository(), new CirculationRepository(), audit, clock);
    }

    // ---- helpers
    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    /** Issues a copy today (as the given user) and returns the loan item id. */
    long lend(Session by, long studentId, long copyId, int dueInDays) throws Exception {
        circulation.issue(by, new IssueRequest(studentId, List.of(copyId), TODAY.plusDays(dueInDays)));
        return itemOf(copyId);
    }

    /** Records a loan directly, as if issued on an earlier date (issued by user 1, the administrator). */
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

    void giveBack(Session by, long itemId, ReturnCondition condition, String notes) {
        circulation.returnLoan(by, new ReturnRequest(itemId, condition, null, notes));
    }

    String text(String sql, Object... args) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    int count(String sql, Object... args) throws Exception {
        return Integer.parseInt(text(sql, args));
    }

    String copyStatus(long copyId) throws Exception {
        return text("SELECT status FROM book_copies WHERE id = ?", copyId);
    }

    HistoryFilter filter(String search, HistoryStatus status) {
        return new HistoryFilter(search, null, null, status, null, null, HistorySort.NEWEST);
    }

    List<HistoryEntry> all(Session who, HistoryFilter f) {
        return svc.history(who, f, 0, 100).items();
    }

    List<String> titles(List<HistoryEntry> entries) {
        return entries.stream().map(HistoryEntry::bookTitle).toList();
    }

    // ---- listing
    @Test
    void listsLoansNewestFirstWithAllDisplayFields() throws Exception {
        long ana = student("Ana", "Reyes");
        long copyA = oneCopy("Old book");
        long copyB = oneCopy("New book");
        long itemA = lendRaw(ana, copyA, "2026-11-01", "2026-11-15");
        giveBack(admin, itemA, ReturnCondition.MINOR_DAMAGE, "Torn cover");
        lend(admin, ana, copyB, 7);

        PageResult<HistoryEntry> page = svc.history(admin, HistoryFilter.none(), 0, 10);
        assertEquals(2, page.total());
        HistoryEntry newest = page.items().get(0);
        assertEquals("New book", newest.bookTitle());
        assertEquals(LoanStatus.ACTIVE, newest.status());
        assertEquals("Reyes, Ana M.", newest.studentName());
        assertEquals("Admin", newest.issuedBy());
        assertNull(newest.returnDate());
        assertNull(newest.condition());
        assertTrue(newest.transactionCode().matches("T\\d{6}"));
        assertTrue(newest.bookCode().matches("B\\d{6}"));
        assertTrue(newest.copyCode().startsWith(newest.bookCode()));

        HistoryEntry older = page.items().get(1);
        assertEquals(LoanStatus.RETURNED, older.status());
        assertEquals(ReturnCondition.MINOR_DAMAGE, older.condition());
        assertEquals(TODAY.toString(), older.returnDate());
        assertEquals(8, older.daysLate(), "returned 8 days after the due date");
        assertEquals("Torn cover", older.notes());
        assertEquals("Admin", older.returnedBy());
    }

    @Test
    void statusFiltersSeparateOnLoanOverdueReturnedLostAndReversed() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("On time"), 5);
        lendRaw(ana, oneCopy("Late one"), "2026-10-01", "2026-11-10");
        long returned = lendRaw(ana, oneCopy("Came back"), "2026-10-02", "2026-11-10");
        giveBack(admin, returned, ReturnCondition.GOOD, "");
        long lost = lendRaw(ana, oneCopy("Gone"), "2026-10-03", "2026-11-10");
        giveBack(admin, lost, ReturnCondition.LOST, "Lost on the bus");
        long ben = student("Ben", "Cruz");
        long wrong = lend(admin, ben, oneCopy("By mistake"), 5);
        svc.reverse(admin, wrong, "Wrong student");

        assertEquals(List.of("On time"), titles(all(admin, filter(null, HistoryStatus.ACTIVE))));
        assertEquals(List.of("Late one"), titles(all(admin, filter(null, HistoryStatus.OVERDUE))));
        assertEquals(List.of("Came back"), titles(all(admin, filter(null, HistoryStatus.RETURNED))));
        assertEquals(List.of("Gone"), titles(all(admin, filter(null, HistoryStatus.LOST))));
        assertEquals(List.of("By mistake"), titles(all(admin, filter(null, HistoryStatus.REVERSED))));
        assertEquals(5, all(admin, HistoryFilter.none()).size());

        HistoryEntry late = all(admin, filter(null, HistoryStatus.OVERDUE)).get(0);
        assertEquals(LoanStatus.OVERDUE, late.status());
        assertEquals(13, late.daysLate());
    }

    @Test
    void dueTodayIsStillOnLoanNotOverdue() throws Exception {
        long ana = student("Ana", "Reyes");
        lendRaw(ana, oneCopy("Due today"), "2026-11-10", "2026-11-23");
        assertEquals(1, all(admin, filter(null, HistoryStatus.ACTIVE)).size());
        assertTrue(all(admin, filter(null, HistoryStatus.OVERDUE)).isEmpty());
    }

    @Test
    void issueDateRangeIsInclusiveAndRejectsBackwardsRanges() throws Exception {
        long ana = student("Ana", "Reyes");
        lendRaw(ana, oneCopy("Oct"), "2026-10-31", "2026-11-30");
        lendRaw(ana, oneCopy("Nov first"), "2026-11-01", "2026-11-30");
        lendRaw(ana, oneCopy("Nov tenth"), "2026-11-10", "2026-11-30");
        lendRaw(ana, oneCopy("Nov eleventh"), "2026-11-11", "2026-11-30");

        HistoryFilter f = new HistoryFilter(null, null, null, null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10),
                HistorySort.OLDEST);
        assertEquals(List.of("Nov first", "Nov tenth"), titles(all(admin, f)));

        HistoryFilter onlyFrom = new HistoryFilter(null, null, null, null, LocalDate.of(2026, 11, 10), null, HistorySort.OLDEST);
        assertEquals(List.of("Nov tenth", "Nov eleventh"), titles(all(admin, onlyFrom)));

        HistoryFilter backwards = new HistoryFilter(null, null, null, null, LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 1),
                HistorySort.NEWEST);
        assertThrows(ValidationException.class, () -> svc.history(admin, backwards, 0, 10));
    }

    @Test
    void studentBookAndGeneralSearchFilters() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long copyA = oneCopy("Chemistry Basics");
        long copyB = oneCopy("World History");
        lend(admin, ana, copyA, 7);
        lend(admin, ben, copyB, 7);
        String anaNo = text("SELECT student_no FROM students WHERE id = ?", ana);
        String copyCodeB = text("SELECT copy_code FROM book_copies WHERE id = ?", copyB);

        assertEquals(List.of("Chemistry Basics"), titles(all(admin,
                new HistoryFilter(null, "Reyes", null, null, null, null, HistorySort.NEWEST))));
        assertEquals(List.of("Chemistry Basics"), titles(all(admin,
                new HistoryFilter(null, anaNo, null, null, null, null, HistorySort.NEWEST))));
        assertEquals(List.of("World History"), titles(all(admin,
                new HistoryFilter(null, null, "history", null, null, null, HistorySort.NEWEST))));
        assertEquals(List.of("World History"), titles(all(admin,
                new HistoryFilter(null, null, copyCodeB, null, null, null, HistorySort.NEWEST))));
        assertEquals(List.of("World History"), titles(all(admin, filter("Cruz", null))));
        assertEquals(List.of("World History"), titles(all(admin, filter(copyCodeB, null))));
        assertTrue(all(admin, new HistoryFilter(null, "Reyes", "History", null, null, null, HistorySort.NEWEST)).isEmpty());
        // staff names are searchable too
        assertEquals(2, all(admin, filter("Admin", null)).size());
    }

    @Test
    void searchByTransactionNumberAcceptsCodeOrPlainNumber() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("First"), 7);
        lend(admin, ana, oneCopy("Second"), 7);
        HistoryEntry second = all(admin, HistoryFilter.none()).get(0);
        assertEquals("Second", second.bookTitle());

        assertEquals(List.of("Second"), titles(all(admin, filter(second.transactionCode(), null))));
        assertEquals(List.of("Second"), titles(all(admin, filter(second.transactionCode().toLowerCase(), null))));
        // a plain number may also match a student ID, so the loan only has to be among the results
        assertTrue(titles(all(admin, filter(String.valueOf(second.transactionId()), null))).contains("Second"));
    }

    @Test
    void searchTreatsPercentAndUnderscoreLiterally() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("100% Pure"), 7);
        lend(admin, ana, oneCopy("Plain"), 7);
        assertEquals(List.of("100% Pure"), titles(all(admin, filter("100%", null))));
        assertTrue(all(admin, filter("%", null)).size() == 1);
        assertTrue(all(admin, filter("_", null)).isEmpty());
    }

    @Test
    void sortOrdersWorkAndPagingKeepsTotals() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Abad");
        lendRaw(ana, oneCopy("Zoology"), "2026-11-01", "2026-11-20");
        lendRaw(ben, oneCopy("Algebra"), "2026-11-02", "2026-11-10");
        lendRaw(ana, oneCopy("Music"), "2026-11-03", "2026-11-15");

        HistoryFilter byBook = new HistoryFilter(null, null, null, null, null, null, HistorySort.BOOK);
        assertEquals(List.of("Algebra", "Music", "Zoology"), titles(all(admin, byBook)));
        HistoryFilter byStudent = new HistoryFilter(null, null, null, null, null, null, HistorySort.STUDENT);
        assertEquals("Abad", all(admin, byStudent).get(0).studentName().split(",")[0]);
        HistoryFilter dueSoon = new HistoryFilter(null, null, null, null, null, null, HistorySort.DUE_EARLIEST);
        assertEquals(List.of("Algebra", "Music", "Zoology"), titles(all(admin, dueSoon)));
        HistoryFilter dueLast = new HistoryFilter(null, null, null, null, null, null, HistorySort.DUE_LATEST);
        assertEquals(List.of("Zoology", "Music", "Algebra"), titles(all(admin, dueLast)));
        HistoryFilter oldest = new HistoryFilter(null, null, null, null, null, null, HistorySort.OLDEST);
        assertEquals(List.of("Zoology", "Algebra", "Music"), titles(all(admin, oldest)));

        PageResult<HistoryEntry> second = svc.history(admin, oldest, 2, 2);
        assertEquals(3, second.total());
        assertEquals(List.of("Music"), titles(second.items()));
    }

    @Test
    void emptyHistoryGivesEmptyPage() {
        PageResult<HistoryEntry> page = svc.history(admin, HistoryFilter.none(), 0, 10);
        assertEquals(0, page.total());
        assertTrue(page.items().isEmpty());
    }

    // ---- who may see what
    @Test
    void assistantSeesOnlyLoansTheyIssuedOrTookBack() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long mine = lend(assistant, ana, oneCopy("Mine"), 7);
        lend(admin, ana, oneCopy("Admin's"), 7);
        lend(otherAssistant, ben, oneCopy("Other's"), 7);
        long adminLoanReturnedByMe = lend(admin, ben, oneCopy("Admin's, I returned it"), 7);
        giveBack(assistant, adminLoanReturnedByMe, ReturnCondition.GOOD, "");

        List<String> visible = titles(all(assistant, HistoryFilter.none()));
        assertEquals(2, visible.size());
        assertTrue(visible.containsAll(List.of("Mine", "Admin's, I returned it")));
        assertEquals(2, svc.history(assistant, HistoryFilter.none(), 0, 10).total());
        assertEquals(1, all(assistant, filter("Mine", null)).size());

        assertEquals(4, all(admin, HistoryFilter.none()).size());
        assertEquals(4, all(librarian, HistoryFilter.none()).size());
        assertEquals(1, all(otherAssistant, HistoryFilter.none()).size());

        assertEquals("Mine", svc.details(assistant, mine).entry().bookTitle());
    }

    @Test
    void assistantCannotOpenSomeoneElsesLoanDetails() throws Exception {
        long ana = student("Ana", "Reyes");
        long adminsLoan = lend(admin, ana, oneCopy("Admin's"), 7);
        assertThrows(ValidationException.class, () -> svc.details(assistant, adminsLoan));
        assertEquals("Admin's", svc.details(librarian, adminsLoan).entry().bookTitle());
    }

    @Test
    void sessionWithoutViewPermissionIsRefused() {
        Session nobody = new Session(99, "x", "X", "ASSISTANT", EnumSet.noneOf(Permission.class),
                Duration.ofMinutes(15), Instant.now(), false);
        assertThrows(AuthorizationException.class, () -> svc.history(nobody, HistoryFilter.none(), 0, 10));
        assertThrows(AuthorizationException.class, () -> svc.details(nobody, 1));
        assertThrows(AuthorizationException.class, () -> svc.exportCsv(nobody, HistoryFilter.none(), tmp.resolve("x.csv")));
    }

    @Test
    void detailsShowCopyStatusAndWhoMayReverse() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Book");
        long item = lend(admin, ana, copy, 7);

        HistoryDetails forAdmin = svc.details(admin, item);
        assertEquals("BORROWED", forAdmin.copyStatus());
        assertTrue(forAdmin.canReverse());
        assertTrue(forAdmin.corrections().isEmpty());
        assertFalse(svc.details(librarian, item).canReverse());
        assertThrows(ValidationException.class, () -> svc.details(admin, 999_999));
    }

    // ---- reversal
    @Test
    void reversingAnOpenLoanFreesTheCopyKeepsTheRecordAndLeavesATrail() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Issued by mistake");
        long item = lend(admin, ana, copy, 7);
        assertEquals("BORROWED", copyStatus(copy));

        svc.reverse(admin, item, "  Issued to the wrong   student ");

        assertEquals("REVERSED", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals("AVAILABLE", copyStatus(copy));
        assertEquals(1, count("SELECT COUNT(*) FROM transactions"), "the original transaction stays");
        HistoryEntry entry = all(admin, HistoryFilter.none()).get(0);
        assertEquals(LoanStatus.REVERSED, entry.status());

        assertEquals(1, count("SELECT COUNT(*) FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals("Issued to the wrong student", text("SELECT reason FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals("REVERSE", text("SELECT action FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals("1", text("SELECT performed_by FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals("{\"item_status\":\"ACTIVE\",\"copy_status\":\"BORROWED\",\"return_date\":null,\"return_condition\":null}",
                text("SELECT before_json FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals("{\"item_status\":\"REVERSED\",\"copy_status\":\"AVAILABLE\",\"return_date\":null,\"return_condition\":null}",
                text("SELECT after_json FROM transaction_corrections WHERE item_id = ?", item));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'TRANSACTION_REVERSED' AND entity_id = ?", String.valueOf(item)));
        String details = text("SELECT details FROM audit_logs WHERE action = 'TRANSACTION_REVERSED'");
        assertTrue(details.contains("reason=Issued to the wrong student"));

        HistoryDetails d = svc.details(admin, item);
        assertEquals(1, d.corrections().size());
        assertEquals("Reversed", d.corrections().get(0).action());
        assertEquals("Admin", d.corrections().get(0).performedBy());
        assertFalse(d.canReverse());

        // the copy can be lent again, and the student's count dropped
        long ben = student("Ben", "Cruz");
        circulation.issue(admin, new IssueRequest(ben, List.of(copy), TODAY.plusDays(7)));
        assertEquals("BORROWED", copyStatus(copy));
        assertEquals(0, count("SELECT COUNT(*) FROM transaction_items ti JOIN transactions t ON t.id = ti.transaction_id "
                + "WHERE t.student_id = ? AND ti.status = 'ACTIVE'", ana));
    }

    @Test
    void reversingAReturnedLoanLeavesTheCopyAsItIs() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Came back damaged");
        long item = lend(admin, ana, copy, 7);
        giveBack(admin, item, ReturnCondition.DAMAGED, "Water damage");
        assertEquals("DAMAGED", copyStatus(copy));

        svc.reverse(admin, item, "Recorded against the wrong loan");

        assertEquals("REVERSED", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals("DAMAGED", copyStatus(copy), "the book physically came back damaged");
        assertEquals(1, count("SELECT COUNT(*) FROM returns WHERE item_id = ?", item), "the return row is kept");
        assertTrue(text("SELECT before_json FROM transaction_corrections WHERE item_id = ?", item)
                .contains("\"item_status\":\"RETURNED\""));
        assertTrue(text("SELECT before_json FROM transaction_corrections WHERE item_id = ?", item)
                .contains("\"return_condition\":\"DAMAGED\""));
    }

    @Test
    void reversingALostLoanKeepsTheCopyLost() throws Exception {
        long ana = student("Ana", "Reyes");
        long copy = oneCopy("Lost book");
        long item = lend(admin, ana, copy, 7);
        giveBack(admin, item, ReturnCondition.LOST, "Lost on the bus");
        svc.reverse(admin, item, "Student found it, wrong record");
        assertEquals("LOST", copyStatus(copy));
        assertEquals(LoanStatus.REVERSED, all(admin, HistoryFilter.none()).get(0).status());
    }

    @Test
    void reversalNeedsAReasonAndWorksOnlyOnce() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(admin, ana, oneCopy("Book"), 7);

        assertThrows(ValidationException.class, () -> svc.reverse(admin, item, ""));
        assertThrows(ValidationException.class, () -> svc.reverse(admin, item, "  ok "));
        assertThrows(ValidationException.class, () -> svc.reverse(admin, item, "x".repeat(256)));
        assertEquals("ACTIVE", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals(0, count("SELECT COUNT(*) FROM transaction_corrections"));

        svc.reverse(admin, item, "Entered twice");
        assertThrows(BusinessRuleException.class, () -> svc.reverse(admin, item, "Entered twice"));
        assertEquals(1, count("SELECT COUNT(*) FROM transaction_corrections"));
        assertThrows(ValidationException.class, () -> svc.reverse(admin, 999_999, "No such loan"));
    }

    @Test
    void onlyAdministratorsMayReverse() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(admin, ana, oneCopy("Book"), 7);
        assertThrows(AuthorizationException.class, () -> svc.reverse(librarian, item, "Not allowed"));
        assertThrows(AuthorizationException.class, () -> svc.reverse(assistant, item, "Not allowed"));
        assertEquals("ACTIVE", text("SELECT status FROM transaction_items WHERE id = ?", item));
        assertEquals(0, count("SELECT COUNT(*) FROM transaction_corrections"));
    }

    @Test
    void reversedLoanCannotBeReturnedAnymore() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(admin, ana, oneCopy("Book"), 7);
        svc.reverse(admin, item, "Entered by mistake");
        assertThrows(BusinessRuleException.class, () -> giveBack(admin, item, ReturnCondition.GOOD, ""));
    }

    @Test
    void historyRowsAndCorrectionsCannotBeDeletedOrEdited() throws Exception {
        long ana = student("Ana", "Reyes");
        long item = lend(admin, ana, oneCopy("Book"), 7);
        svc.reverse(admin, item, "Entered by mistake");
        try (Connection c = db.getConnection(); Statement st = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> st.execute("DELETE FROM transaction_items"));
            assertThrows(java.sql.SQLException.class, () -> st.execute("DELETE FROM transactions"));
            assertThrows(java.sql.SQLException.class, () -> st.execute("DELETE FROM transaction_corrections"));
            assertThrows(java.sql.SQLException.class, () -> st.execute("UPDATE transaction_corrections SET reason = 'edited'"));
        }
    }

    // ---- export
    @Test
    void exportWritesCsvWithBomHeaderAndOneLinePerRecord() throws Exception {
        long ana = student("Ana", "Reyes");
        long ben = student("Ben", "Cruz");
        long item = lendRaw(ana, oneCopy("Chemistry, Basics"), "2026-11-01", "2026-11-15");
        giveBack(admin, item, ReturnCondition.MINOR_DAMAGE, "Torn \"cover\"");
        lend(admin, ben, oneCopy("World History"), 7);

        Path file = tmp.resolve("history.csv");
        int written = svc.exportCsv(admin, HistoryFilter.none(), file);
        assertEquals(2, written);

        String content = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(content.startsWith("﻿Transaction ID,Student ID,Student,Book ID,Book title,Copy ID,"));
        String[] lines = content.split("\r\n");
        assertEquals(3, lines.length);
        assertTrue(content.contains("\"Chemistry, Basics\""), "commas are quoted");
        assertTrue(content.contains("\"Torn \"\"cover\"\"\""), "quotes are doubled");
        assertTrue(content.contains(",Returned,Minor damage,8,"));
        assertTrue(content.contains(",On loan,,0,"));

        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'TRANSACTIONS_EXPORTED'"));
        assertTrue(text("SELECT details FROM audit_logs WHERE action = 'TRANSACTIONS_EXPORTED'").contains("records=2"));
    }

    @Test
    void exportRespectsFiltersAndTheViewersScope() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(assistant, ana, oneCopy("Mine"), 7);
        lend(admin, ana, oneCopy("Not mine"), 7);

        Path mine = tmp.resolve("mine.csv");
        assertEquals(1, svc.exportCsv(assistant, HistoryFilter.none(), mine));
        String content = Files.readString(mine, StandardCharsets.UTF_8);
        assertTrue(content.contains("Mine"));
        assertFalse(content.contains("Not mine"));

        Path overdue = tmp.resolve("overdue.csv");
        assertThrows(BusinessRuleException.class, () -> svc.exportCsv(admin, filter(null, HistoryStatus.OVERDUE), overdue));
        assertFalse(Files.exists(overdue), "no file is created when there is nothing to export");
    }

    @Test
    void exportNeutralisesSpreadsheetFormulas() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("=HYPERLINK(\"http://x\")"), 7);
        Path file = tmp.resolve("f.csv");
        svc.exportCsv(admin, HistoryFilter.none(), file);
        String content = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(content.contains(",=HYPERLINK"), "a cell must not start with =");
        assertTrue(content.contains("'=HYPERLINK"));
    }

    @Test
    void exportToAnUnwritableLocationGivesAFriendlyError() throws Exception {
        long ana = student("Ana", "Reyes");
        lend(admin, ana, oneCopy("Book"), 7);
        Path impossible = tmp.resolve("no-such-folder").resolve("x.csv");
        BusinessRuleException e = assertThrows(BusinessRuleException.class,
                () -> svc.exportCsv(admin, HistoryFilter.none(), impossible));
        assertTrue(e.getMessage().contains("could not be written"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'TRANSACTIONS_EXPORTED'"));
    }
}
