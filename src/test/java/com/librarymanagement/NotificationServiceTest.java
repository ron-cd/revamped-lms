package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.NotificationRepository;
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
import com.librarymanagement.services.NotificationService;
import com.librarymanagement.services.NotificationService.Destination;
import com.librarymanagement.services.NotificationService.Group;
import com.librarymanagement.services.NotificationService.Level;
import com.librarymanagement.services.NotificationService.NotificationFilter;
import com.librarymanagement.services.NotificationService.NotificationItem;
import com.librarymanagement.services.NotificationService.NotificationType;
import com.librarymanagement.services.NotificationService.View;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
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

class NotificationServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    AuditRepository audit;
    Clock clock;
    NotificationService svc;
    SettingsService settingsSvc;
    CirculationService circulation;
    StudentService students;
    BookService books;
    Session admin;
    Session librarian;
    Session assistant;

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
        svc = newService();
    }

    NotificationService newService() {
        return new NotificationService(db, new NotificationRepository(), audit, new SettingsRepository(), clock);
    }

    // ---- helpers
    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    /** Issues a loan today, due in the given number of days; returns the loan item id. */
    long lend(long studentId, long copyId, int dueInDays) {
        circulation.issue(admin, new IssueRequest(studentId, List.of(copyId), TODAY.plusDays(dueInDays)));
        return itemOf(copyId);
    }

    /** A loan that was issued and is due on exact dates (to make it overdue). */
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

    long overdueLoan(String first, String last, String title) {
        return lendRaw(student(first, last), oneCopy(title), "2026-11-01", "2026-11-10");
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

    /** An audit entry with an exact time, as if the event had just happened. */
    void event(Long userId, String action, String entityType, String entityId, String details, String old, String now,
               String createdAt) {
        db.inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_logs(user_id, action, entity_type, entity_id, "
                    + "details, old_value, new_value, created_at) VALUES(?,?,?,?,?,?,?,?)")) {
                ps.setObject(1, userId);
                ps.setString(2, action);
                ps.setString(3, entityType);
                ps.setString(4, entityId);
                ps.setString(5, details);
                ps.setString(6, old);
                ps.setString(7, now);
                ps.setString(8, createdAt);
                ps.executeUpdate();
            }
            return null;
        });
    }

    void event(Long userId, String action, String entityType, String entityId, String details) {
        event(userId, action, entityType, entityId, details, null, null, "2026-11-22T08:00:00Z");
    }

    void prefs(boolean dueSoon, int days, boolean overdue, boolean loanEvents, boolean backup, boolean adminEvents) {
        Settings s = settingsSvc.load(admin);
        settingsSvc.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(),
                s.timeFormat(), dueSoon, days, overdue, loanEvents, backup, adminEvents));
    }

    List<NotificationItem> all(Session s) {
        return svc.list(s, new NotificationFilter(View.ALL, null), 0, 100).items();
    }

    List<NotificationItem> unread(Session s) {
        return svc.list(s, NotificationFilter.unread(), 0, 100).items();
    }

    List<NotificationItem> ofType(Session s, NotificationType type) {
        return all(s).stream().filter(n -> n.type() == type).toList();
    }

    int rows(String type) {
        return Integer.parseInt(text("SELECT COUNT(*) FROM notifications WHERE type = ?", type));
    }

    // ---- permissions
    @Test
    void everythingNeedsPermissionToViewNotifications() {
        Session nobody = new Session(60, "x", "X", "NONE", EnumSet.noneOf(Permission.class), Duration.ofMinutes(15),
                Instant.now(), false);
        assertThrows(AuthorizationException.class, () -> svc.refresh(nobody));
        assertThrows(AuthorizationException.class, () -> svc.unreadCount(nobody));
        assertThrows(AuthorizationException.class, () -> svc.list(nobody, NotificationFilter.unread(), 0, 10));
        assertThrows(AuthorizationException.class, () -> svc.setRead(nobody, 1, true));
        assertThrows(AuthorizationException.class, () -> svc.archive(nobody, 1));
        assertThrows(AuthorizationException.class, () -> svc.markAllRead(nobody));
        assertThrows(AuthorizationException.class, () -> svc.archiveRead(nobody));
    }

    // ---- overdue and due soon
    @Test
    void overdueSummaryIsRaisedOnlyWhenTheSetOfLoansChanges() {
        assertEquals(0, svc.refresh(admin));
        overdueLoan("Ana", "Reyes", "Late One");

        assertEquals(1, svc.refresh(admin));
        List<NotificationItem> first = unread(admin);
        assertEquals(1, first.size());
        assertEquals(NotificationType.OVERDUE, first.get(0).type());
        assertEquals("Overdue books", first.get(0).title());
        assertTrue(first.get(0).message().contains("1 book is overdue, borrowed by 1 student"), first.get(0).message());

        assertEquals(0, svc.refresh(admin), "same situation, no new notification");
        assertEquals(1, rows("OVERDUE"));

        svc.setRead(admin, first.get(0).id(), true);
        assertEquals(0, svc.refresh(admin));
        assertEquals(0, unread(admin).size(), "a read summary is not nagged about again");

        overdueLoan("Ben", "Cruz", "Late Two");
        assertEquals(1, svc.refresh(admin));
        List<NotificationItem> second = unread(admin);
        assertEquals(1, second.size(), "the same notification, updated and unread again");
        assertEquals(first.get(0).id(), second.get(0).id());
        assertTrue(second.get(0).message().contains("2 books are overdue, borrowed by 2 students"), second.get(0).message());
        assertEquals(1, rows("OVERDUE"));
    }

    @Test
    void theSummaryIsArchivedWhenNothingIsOverdueAndRaisedAgainLater() {
        long item = overdueLoan("Ana", "Reyes", "Late One");
        svc.refresh(admin);
        assertEquals(1, svc.unreadCount(admin));

        circulation.returnLoan(admin, new ReturnRequest(item, ReturnCondition.GOOD, null, ""));
        assertEquals(1, svc.refresh(admin));
        assertEquals(0, svc.unreadCount(admin));
        assertEquals(0, all(admin).size());
        assertEquals(1, svc.list(admin, new NotificationFilter(View.ARCHIVED, null), 0, 10).total());

        overdueLoan("Ben", "Cruz", "Late Two");
        assertEquals(1, svc.refresh(admin));
        assertEquals(1, unread(admin).size());
        assertEquals(0, svc.list(admin, new NotificationFilter(View.ARCHIVED, null), 0, 10).total());
    }

    @Test
    void dueSoonUsesTheConfiguredNumberOfDays() {
        lend(student("Ana", "Reyes"), oneCopy("In two days"), 2);
        lend(student("Ben", "Cruz"), oneCopy("In five days"), 5);

        svc.refresh(admin);
        List<NotificationItem> soon = ofType(admin, NotificationType.DUE_SOON);
        assertEquals(1, soon.size());
        assertEquals("Books due soon", soon.get(0).title());
        assertTrue(soon.get(0).message().contains("1 book is due within the next 3 days"), soon.get(0).message());

        prefs(true, 7, true, false, true, true);
        assertEquals(1, svc.refresh(admin));
        soon = ofType(admin, NotificationType.DUE_SOON);
        assertEquals(1, soon.size());
        assertTrue(soon.get(0).message().contains("2 books are due within the next 7 days, borrowed by 2 students"),
                soon.get(0).message());
        assertFalse(soon.get(0).read());

        prefs(true, 1, true, false, true, true);
        svc.refresh(admin);
        assertEquals(0, ofType(admin, NotificationType.DUE_SOON).size(), "nothing is due today or tomorrow");
    }

    @Test
    void aLoanDueTodayIsDueSoonNotOverdue() {
        lendRaw(student("Ana", "Reyes"), oneCopy("Due today"), "2026-11-16", "2026-11-23");
        svc.refresh(admin);
        assertEquals(1, ofType(admin, NotificationType.DUE_SOON).size());
        assertEquals(0, ofType(admin, NotificationType.OVERDUE).size());
    }

    @Test
    void turningAPreferenceOffStopsAndArchivesItsSummary() {
        overdueLoan("Ana", "Reyes", "Late One");
        svc.refresh(admin);
        assertEquals(1, ofType(admin, NotificationType.OVERDUE).size());

        prefs(true, 3, false, false, true, true);
        svc.refresh(admin);
        assertEquals(0, ofType(admin, NotificationType.OVERDUE).size());
        assertEquals(0, svc.unreadCount(admin));

        prefs(true, 3, true, false, true, true);
        svc.refresh(admin);
        assertEquals(1, ofType(admin, NotificationType.OVERDUE).size(), "back on: summary returns");
    }

    @Test
    void assistantsSeeDueDateSummariesToo() {
        overdueLoan("Ana", "Reyes", "Late One");
        svc.refresh(assistant);
        assertEquals(1, svc.unreadCount(assistant));
        assertEquals(NotificationType.OVERDUE, unread(assistant).get(0).type());
    }

    // ---- application events
    @Test
    void borrowingAndReturnNotificationsAreOffUntilEnabled() {
        svc.refresh(admin);
        long ana = student("Ana", "Reyes");
        long item = lend(ana, oneCopy("Dune"), 14);
        svc.refresh(admin);
        assertEquals(0, ofType(admin, NotificationType.LOAN_ISSUED).size(), "off by default");

        prefs(true, 3, true, true, true, true);
        svc.refresh(admin); // consumes nothing new
        long item2 = lend(ana, oneCopy("Emma"), 14);
        svc.refresh(admin);
        List<NotificationItem> issued = ofType(admin, NotificationType.LOAN_ISSUED);
        assertEquals(1, issued.size());
        assertEquals("Books issued", issued.get(0).title());
        assertTrue(issued.get(0).message().contains("1 book issued to Reyes, Ana M."), issued.get(0).message());
        assertEquals(Level.SUCCESS, issued.get(0).type().level());

        circulation.returnLoan(admin, new ReturnRequest(item2, ReturnCondition.GOOD, null, ""));
        svc.refresh(admin);
        List<NotificationItem> returned = ofType(admin, NotificationType.LOAN_RETURNED);
        assertEquals(1, returned.size());
        assertTrue(returned.get(0).message().contains("\"Emma\" was returned by Reyes, Ana M."), returned.get(0).message());
        assertTrue(returned.get(0).message().contains("received by Admin"), returned.get(0).message());
        assertNotEquals(item, item2);
    }

    @Test
    void eventsFromBeforeTheFirstCheckAreNotTurnedIntoNotifications() {
        prefs(true, 3, true, true, true, true);
        lend(student("Ana", "Reyes"), oneCopy("Dune"), 14);
        svc.refresh(admin); // first check only marks the starting point
        svc.refresh(admin);
        assertEquals(0, ofType(admin, NotificationType.LOAN_ISSUED).size());
    }

    @Test
    void eventsOlderThanThreeDaysAreIgnored() {
        svc.refresh(admin);
        event(null, "SYSTEM_WARNING", null, null, "old warning", null, null, "2026-11-10T00:00:00Z");
        event(null, "SYSTEM_WARNING", null, null, "recent warning", null, null, "2026-11-22T00:00:00Z");
        svc.refresh(admin);
        List<NotificationItem> warnings = ofType(admin, NotificationType.SYSTEM_WARNING);
        assertEquals(1, warnings.size());
        assertEquals("recent warning", warnings.get(0).message());
    }

    @Test
    void administrativeEventsReachAdministratorsOnly() {
        svc.refresh(admin);
        event(3L, "ACCOUNT_LOCKED", "user", "3", "minutes=15");
        audit(1L, "ROLE_CHANGED", "user", "3", "username=asst", "ASSISTANT", "LIBRARIAN");
        event(1L, "TRANSACTION_REVERSED", "transaction_item", "7", "transaction=T-000007; student=S1; reason=wrong student");
        svc.refresh(admin);

        List<NotificationItem> items = ofType(admin, NotificationType.ADMIN_EVENT);
        assertEquals(3, items.size());
        assertEquals(3, svc.unreadCount(admin));
        assertTrue(items.stream().anyMatch(n -> n.title().equals("Account locked")
                && n.message().contains("The account \"asst\" was locked")), items.toString());
        assertTrue(items.stream().anyMatch(n -> n.title().equals("Role changed")
                && n.message().contains("Admin changed the role of asst from ASSISTANT to LIBRARIAN.")), items.toString());
        assertTrue(items.stream().anyMatch(n -> n.title().equals("Loan reversed")
                && n.message().contains("reason=wrong student")), items.toString());
        assertEquals(Destination.AUDIT_LOGS, items.get(0).destination());

        assertEquals(0, svc.unreadCount(librarian));
        assertEquals(0, all(librarian).size());
        assertEquals(0, svc.unreadCount(assistant));

        prefs(true, 3, true, false, true, false);
        svc.refresh(admin);
        event(3L, "ACCOUNT_LOCKED", "user", "3", "minutes=15");
        svc.refresh(admin);
        assertEquals(3, ofType(admin, NotificationType.ADMIN_EVENT).size(), "switched off: no new ones");
    }

    private void audit(Long userId, String action, String type, String id, String details, String old, String now) {
        event(userId, action, type, id, details, old, now, "2026-11-22T08:00:00Z");
    }

    @Test
    void backupAndSystemNotificationsGoToAdministrators() {
        svc.refresh(admin);
        event(1L, "BACKUP_COMPLETED", null, null, "Backup saved");
        event(1L, "BACKUP_FAILED", null, null, "The backup folder is not writable");
        event(null, "SYSTEM_WARNING", null, null, "Database check found a problem");
        svc.refresh(admin);

        assertEquals(1, ofType(admin, NotificationType.BACKUP_COMPLETED).size());
        assertEquals(Level.DANGER, ofType(admin, NotificationType.BACKUP_FAILED).get(0).type().level());
        assertEquals(1, ofType(admin, NotificationType.SYSTEM_WARNING).size());
        assertEquals(0, all(librarian).size());

        prefs(true, 3, true, false, false, true);
        event(1L, "BACKUP_COMPLETED", null, null, "Backup saved again");
        event(null, "SYSTEM_WARNING", null, null, "Another warning");
        svc.refresh(admin);
        assertEquals(1, ofType(admin, NotificationType.BACKUP_COMPLETED).size(), "backup notices switched off");
        assertEquals(2, ofType(admin, NotificationType.SYSTEM_WARNING).size(), "warnings cannot be switched off");
    }

    @Test
    void restoreEventsAreNotifiedAccordingToThePreferences() {
        svc.refresh(admin);
        event(null, "RESTORE_COMPLETED", null, null, "Database restored from a.db by Admin (admin).");
        event(1L, "RESTORE_FAILED", null, null, "Restoring b.db failed. Your current data was not changed.");
        svc.refresh(admin);

        List<NotificationItem> restored = ofType(admin, NotificationType.ADMIN_EVENT);
        assertEquals(1, restored.size());
        assertEquals("Database restored", restored.get(0).title());
        assertEquals("Database restored from a.db by Admin (admin).", restored.get(0).message());
        List<NotificationItem> failed = ofType(admin, NotificationType.BACKUP_FAILED);
        assertEquals(1, failed.size());
        assertEquals("Restore failed", failed.get(0).title());
        assertEquals(0, all(librarian).size());

        prefs(true, 3, true, false, false, false); // backup and administrative notices off
        event(null, "RESTORE_COMPLETED", null, null, "Database restored from c.db by Admin (admin).");
        event(1L, "RESTORE_FAILED", null, null, "Restoring d.db failed.");
        svc.refresh(admin);
        assertEquals(1, ofType(admin, NotificationType.ADMIN_EVENT).size());
        assertEquals(1, ofType(admin, NotificationType.BACKUP_FAILED).size());
    }

    @Test
    void eachEventProducesOneNotificationEvenAfterARestart() {
        svc.refresh(admin);
        event(1L, "SYSTEM_WARNING", null, null, "warning");
        svc.refresh(admin);
        svc.refresh(admin);
        newService().refresh(admin);
        assertEquals(1, rows("SYSTEM_WARNING"));
    }

    @Test
    void longMessagesAreShortened() {
        svc.refresh(admin);
        event(null, "SYSTEM_WARNING", null, null, "x".repeat(500));
        svc.refresh(admin);
        String message = ofType(admin, NotificationType.SYSTEM_WARNING).get(0).message();
        assertTrue(message.length() <= 240, "length " + message.length());
        assertTrue(message.endsWith("..."));
    }

    // ---- reading and managing
    @Test
    void readUnreadArchiveAndClear() {
        svc.refresh(admin);
        event(null, "SYSTEM_WARNING", null, null, "one");
        event(null, "SYSTEM_WARNING", null, null, "two");
        event(null, "SYSTEM_WARNING", null, null, "three");
        svc.refresh(admin);
        assertEquals(3, svc.unreadCount(admin));

        long id = unread(admin).get(0).id();
        svc.setRead(admin, id, true);
        assertEquals(2, svc.unreadCount(admin));
        assertEquals(3, all(admin).size(), "read ones stay in All");
        svc.setRead(admin, id, false);
        assertEquals(3, svc.unreadCount(admin));

        assertEquals(3, svc.markAllRead(admin));
        assertEquals(0, svc.unreadCount(admin));
        assertEquals(0, svc.markAllRead(admin));

        assertEquals(3, svc.archiveRead(admin));
        assertEquals(0, all(admin).size());
        PageResult<NotificationItem> archived = svc.list(admin, new NotificationFilter(View.ARCHIVED, null), 0, 10);
        assertEquals(3, archived.total());
        assertTrue(archived.items().stream().allMatch(NotificationItem::archived));

        svc.restore(admin, archived.items().get(0).id());
        assertEquals(1, all(admin).size());
        assertTrue(all(admin).get(0).read(), "restoring keeps the read state");

        svc.setRead(admin, id, false);
        svc.archive(admin, id);
        assertEquals(0, svc.unreadCount(admin), "archiving also marks it read");
    }

    @Test
    void listsCanBeFilteredByGroupAndPagedNewestFirst() {
        svc.refresh(admin);
        overdueLoan("Ana", "Reyes", "Late One");
        event(null, "SYSTEM_WARNING", null, null, "oldest", null, null, "2026-11-21T08:00:00Z");
        event(null, "SYSTEM_WARNING", null, null, "middle", null, null, "2026-11-22T08:00:00Z");
        event(null, "SYSTEM_WARNING", null, null, "newest", null, null, "2026-11-22T20:00:00Z");
        svc.refresh(admin);

        PageResult<NotificationItem> admins = svc.list(admin,
                new NotificationFilter(View.ALL, Group.ADMINISTRATION), 0, 2);
        assertEquals(3, admins.total());
        assertEquals(List.of("newest", "middle"), admins.items().stream().map(NotificationItem::message).toList());
        assertEquals(List.of("oldest"), svc.list(admin, new NotificationFilter(View.ALL, Group.ADMINISTRATION), 2, 2)
                .items().stream().map(NotificationItem::message).toList());

        PageResult<NotificationItem> due = svc.list(admin, new NotificationFilter(View.ALL, Group.DUE_DATES), 0, 10);
        assertEquals(1, due.total());
        assertEquals(NotificationType.OVERDUE, due.items().get(0).type());
        assertEquals(0, svc.list(admin, new NotificationFilter(View.ALL, Group.BACKUPS), 0, 10).total());
        // Librarians have no administration group at all.
        assertEquals(0, svc.list(librarian, new NotificationFilter(View.ALL, Group.ADMINISTRATION), 0, 10).total());
    }

    @Test
    void notificationsOfTypesYouMayNotSeeCannotBeChanged() {
        svc.refresh(admin);
        event(null, "SYSTEM_WARNING", null, null, "admin only");
        svc.refresh(admin);
        long id = unread(admin).get(0).id();

        assertThrows(ValidationException.class, () -> svc.setRead(librarian, id, true));
        assertThrows(ValidationException.class, () -> svc.archive(librarian, id));
        assertThrows(ValidationException.class, () -> svc.setRead(admin, 999_999, true));
        assertFalse(unread(admin).get(0).read());
        assertFalse(unread(admin).get(0).archived());
        assertEquals(0, svc.markAllRead(librarian));
        assertEquals(1, svc.unreadCount(admin));
    }

    @Test
    void typesKnowTheirLevelAudienceAndDestination() {
        assertEquals(Level.DANGER, NotificationType.OVERDUE.level());
        assertEquals(Level.WARNING, NotificationType.DUE_SOON.level());
        assertEquals(Destination.RETURN_BOOK, NotificationType.OVERDUE.destination());
        assertEquals(Destination.TRANSACTION_HISTORY, NotificationType.LOAN_ISSUED.destination());
        assertEquals(Destination.NONE, NotificationType.BACKUP_FAILED.destination());
        assertEquals(Permission.BACKUP_MANAGE, NotificationType.BACKUP_COMPLETED.audience());
        assertEquals(Permission.NOTIFICATION_VIEW, NotificationType.DUE_SOON.audience());
    }
}
