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
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.BookService;
import com.librarymanagement.services.BookService.BookInput;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StudentInput;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SettingsServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final LocalDate TODAY = LocalDate.of(2026, 11, 23);
    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    DatabaseManager db;
    SettingsService svc;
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
        svc = new SettingsService(db, new SettingsRepository(), audit);
    }

    @AfterEach
    void restoreFormats() {
        DisplayFormats.configure(DisplayFormats.DEFAULT_DATE, DisplayFormats.DEFAULT_TIME);
    }

    // ---- helpers
    Settings current() {
        return svc.load(admin);
    }

    Settings with(int maxActive, int defaultDays, int maxDays, boolean block) {
        Settings s = current();
        return new Settings(s.libraryName(), s.libraryInfo(), maxActive, defaultDays, maxDays, s.renewalsEnabled(),
                s.maxRenewals(), block, s.damagedToMaintenance(), s.studentIdFormat(), s.sessionTimeoutMinutes(),
                s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat());
    }

    String text(String sql, Object... args) throws Exception {
        try (Connection c = db.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
        }
    }

    ValidationException rejected(Settings s) {
        return assertThrows(ValidationException.class, () -> svc.save(admin, s));
    }

    long student(String first, String last) {
        return students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    long oneCopy(String title) {
        long id = books.create(admin, new BookInput("", title, "Author", "", null, null, ""), 1);
        return books.copies(admin, id).get(0).id();
    }

    // ---- reading
    @Test
    void loadsTheSeededDefaults() {
        Settings s = current();
        assertEquals("School Library", s.libraryName());
        assertEquals("", s.libraryInfo());
        assertEquals(3, s.maxActiveLoans());
        assertEquals(14, s.defaultLoanDays());
        assertEquals(60, s.maxLoanDays());
        assertFalse(s.renewalsEnabled());
        assertEquals(1, s.maxRenewals());
        assertTrue(s.blockWhenOverdue());
        assertFalse(s.damagedToMaintenance());
        assertEquals("{YEAR}-{SEQ:5}", s.studentIdFormat());
        assertEquals(15, s.sessionTimeoutMinutes());
        assertEquals(5, s.maxLoginAttempts());
        assertEquals(15, s.lockoutMinutes());
        assertEquals("yyyy-MM-dd", s.dateFormat());
        assertEquals("HH:mm", s.timeFormat());
        assertEquals(SettingsService.defaults(), s, "seeded values match the built-in defaults");
    }

    @Test
    void onlyAdministratorsCanReadOrChangeSettings() {
        Settings s = current();
        assertThrows(AuthorizationException.class, () -> svc.load(librarian));
        assertThrows(AuthorizationException.class, () -> svc.load(assistant));
        assertThrows(AuthorizationException.class, () -> svc.save(librarian, s));
        assertThrows(AuthorizationException.class, () -> svc.save(assistant, s));
    }

    @Test
    void libraryNameIsReadableWithoutASession() {
        assertEquals("School Library", svc.libraryName());
    }

    // ---- saving
    @Test
    void savingPersistsValuesAndAuditsEachChangeWithOldAndNewValue() throws Exception {
        Settings s = current();
        svc.save(admin, new Settings("  Central   Library ", "Open Monday to Friday", 5, 21, 90, true, 2, false, true,
                "{YY}-{SEQ:4}", 30, 4, 20, "dd/MM/yyyy", "hh:mm a"));

        Settings saved = current();
        assertEquals("Central Library", saved.libraryName(), "spaces are tidied");
        assertEquals("Open Monday to Friday", saved.libraryInfo());
        assertEquals(5, saved.maxActiveLoans());
        assertEquals(21, saved.defaultLoanDays());
        assertEquals(90, saved.maxLoanDays());
        assertTrue(saved.renewalsEnabled());
        assertEquals(2, saved.maxRenewals());
        assertFalse(saved.blockWhenOverdue());
        assertTrue(saved.damagedToMaintenance());
        assertEquals("{YY}-{SEQ:4}", saved.studentIdFormat());
        assertEquals(30, saved.sessionTimeoutMinutes());
        assertEquals(4, saved.maxLoginAttempts());
        assertEquals(20, saved.lockoutMinutes());
        assertEquals("dd/MM/yyyy", saved.dateFormat());
        assertEquals("hh:mm a", saved.timeFormat());
        assertNotEquals(s, saved);

        assertEquals("30", text("SELECT value FROM system_settings WHERE key = 'session.timeout_minutes'"));
        assertEquals("1", text("SELECT updated_by FROM system_settings WHERE key = 'loan.max_active'"));
        assertEquals("15", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED'"),
                "all 15 settings differed from the defaults");
        assertEquals("3", text("SELECT old_value FROM audit_logs WHERE action = 'SETTING_CHANGED' AND entity_id = 'loan.max_active'"));
        assertEquals("5", text("SELECT new_value FROM audit_logs WHERE action = 'SETTING_CHANGED' AND entity_id = 'loan.max_active'"));
        assertEquals("1", text("SELECT user_id FROM audit_logs WHERE action = 'SETTING_CHANGED' LIMIT 1"));
    }

    @Test
    void onlyChangedValuesAreWrittenAndAudited() throws Exception {
        svc.save(admin, with(3, 14, 60, true)); // nothing changed
        assertEquals("0", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED'"));

        svc.save(admin, with(4, 14, 60, true));
        assertEquals("1", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED'"));
        assertEquals("loan.max_active", text("SELECT entity_id FROM audit_logs WHERE action = 'SETTING_CHANGED'"));
    }

    @Test
    void auditEntriesNeverContainAnythingButTheSettingValues() throws Exception {
        svc.save(admin, new Settings("Library", "Info", 3, 14, 60, false, 1, true, false, "{YEAR}-{SEQ:5}", 15, 5, 15,
                "yyyy-MM-dd", "HH:mm"));
        String all = text("SELECT group_concat(coalesce(details,'') || coalesce(old_value,'') || coalesce(new_value,''), ' ') "
                + "FROM audit_logs WHERE action = 'SETTING_CHANGED'");
        assertFalse(all.toLowerCase().contains("password"));
    }

    @Test
    void invalidValuesAreRejectedTogetherAndNothingIsSaved() throws Exception {
        Settings s = current();
        Settings bad = new Settings("", "x".repeat(501), 0, 0, 0, false, 9, true, false, "no-sequence", 0, 2, 5000,
                "dd.MM.yy", "H:m");
        ValidationException e = rejected(bad);
        List<String> p = e.problems();
        assertTrue(p.contains("Enter the library name."), p.toString());
        assertTrue(p.stream().anyMatch(x -> x.contains("library information")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Maximum active loans per student must be between 1 and 20")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Default borrowing period")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Maximum renewals per loan must be between 1 and 5")));
        assertTrue(p.stream().anyMatch(x -> x.contains("{SEQ:n}")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Session timeout")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Failed sign-in attempts before lockout must be between 3 and 20")));
        assertTrue(p.stream().anyMatch(x -> x.startsWith("Lockout duration")));
        assertTrue(p.contains("Choose one of the listed date formats."));
        assertTrue(p.contains("Choose one of the listed time formats."));

        assertEquals(s, current(), "nothing was saved");
        assertEquals("0", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED'"));
    }

    @Test
    void longestPeriodCannotBeShorterThanTheDefaultPeriod() {
        ValidationException e = rejected(with(3, 30, 20, true));
        assertTrue(e.problems().stream().anyMatch(x -> x.contains("longest borrowing period cannot be shorter")));
        svc.save(admin, with(3, 30, 30, true));
        assertEquals(30, current().maxLoanDays());
    }

    @Test
    void boundariesAreAccepted() {
        svc.save(admin, new Settings("A", "", 20, 180, 365, true, 5, true, true, "{SEQ:9}", 480, 20, 1440,
                "MMM d, yyyy", "HH:mm"));
        Settings s = current();
        assertEquals(20, s.maxActiveLoans());
        assertEquals(365, s.maxLoanDays());
        svc.save(admin, new Settings("B".repeat(100), "", 1, 1, 1, false, 1, true, false, "{SEQ:1}", 1, 3, 1,
                "yyyy-MM-dd", "HH:mm"));
        assertEquals(1, current().maxActiveLoans());
        assertEquals(100, current().libraryName().length());
        assertThrows(ValidationException.class, () -> svc.save(admin, with(21, 14, 60, true)));
        assertThrows(ValidationException.class, () -> svc.save(admin, new Settings("B".repeat(101), "", 1, 1, 1, false, 1,
                true, false, "{SEQ:1}", 1, 3, 1, "yyyy-MM-dd", "HH:mm")));
    }

    // ---- effects elsewhere
    @Test
    void borrowingLimitFromSettingsIsEnforcedByTheCirculationService() {
        svc.save(admin, with(1, 14, 60, true));
        long ana = student("Ana", "Reyes");
        circulation.issue(admin, new IssueRequest(ana, List.of(oneCopy("First")), TODAY.plusDays(7)));
        BusinessRuleException e = assertThrows(BusinessRuleException.class,
                () -> circulation.issue(admin, new IssueRequest(ana, List.of(oneCopy("Second")), TODAY.plusDays(7))));
        assertTrue(e.getMessage().contains("limit"), e.getMessage());

        svc.save(admin, with(2, 14, 60, true));
        circulation.issue(admin, new IssueRequest(ana, List.of(oneCopy("Third")), TODAY.plusDays(7)));
    }

    @Test
    void borrowingPeriodsFromSettingsReachThePolicy() {
        svc.save(admin, with(3, 21, 45, true));
        CirculationService.LoanPolicy policy = circulation.policy(admin);
        assertEquals(21, policy.defaultDays());
        assertEquals(45, policy.maxDays());
        assertEquals(TODAY.plusDays(21), policy.defaultDueDate());
        assertEquals(TODAY.plusDays(45), policy.latestDueDate());
        assertFalse(policy.renewalsEnabled());
    }

    @Test
    void studentIdFormatFromSettingsIsUsedForNewStudents() {
        Settings s = current();
        svc.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                "S{YY}-{SEQ:4}", s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(),
                s.timeFormat()));
        long id = student("Ana", "Reyes");
        assertEquals("S26-0001", students.profile(admin, id).student().studentNo());
    }

    @Test
    void displayFormatsAreAppliedOnSaveAndAtStartup() {
        Settings s = current();
        svc.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), "dd/MM/yyyy",
                s.timeFormat()));
        assertEquals("23/11/2026", DisplayFormats.date("2026-11-23"));

        DisplayFormats.configure("yyyy-MM-dd", "HH:mm");
        assertEquals("2026-11-23", DisplayFormats.date("2026-11-23"));
        svc.applyDisplayFormats();
        assertEquals("23/11/2026", DisplayFormats.date("2026-11-23"), "start-up reads the saved format");
    }

    @Test
    void sessionTimeoutFromSettingsAppliesAtTheNextSignIn() {
        Settings s = current();
        svc.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), 42, s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat()));
        PasswordHasher hasher = new PasswordHasher();
        AuthService auth = new AuthService(db, new UserRepository(), new SettingsRepository(), new AuditRepository(), hasher,
                new FixedClock());
        assertEquals(42, auth.login("admin", PW.toCharArray()).timeout().toMinutes());
    }
    // ---- notification preferences
    Settings withNotifications(Settings s, boolean dueSoon, int days, boolean overdue, boolean loanEvents,
                               boolean backup, boolean adminEvents) {
        return new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(), s.maxLoanDays(),
                s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(), s.studentIdFormat(),
                s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat(),
                dueSoon, days, overdue, loanEvents, backup, adminEvents);
    }

    @Test
    void notificationPreferencesStartWithSensibleDefaults() {
        Settings s = current();
        assertTrue(s.notifyDueSoon());
        assertEquals(3, s.dueSoonDays());
        assertTrue(s.notifyOverdue());
        assertFalse(s.notifyLoanEvents(), "borrowing confirmations are off until switched on");
        assertTrue(s.notifyBackup());
        assertTrue(s.notifyAdminEvents());
        assertEquals(SettingsService.defaults(), s);
    }

    @Test
    void notificationPreferencesAreSavedAndAudited() throws Exception {
        svc.save(admin, withNotifications(current(), false, 7, true, true, false, true));

        Settings saved = current();
        assertFalse(saved.notifyDueSoon());
        assertEquals(7, saved.dueSoonDays());
        assertTrue(saved.notifyOverdue());
        assertTrue(saved.notifyLoanEvents());
        assertFalse(saved.notifyBackup());
        assertTrue(saved.notifyAdminEvents());

        assertEquals("4", text("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED' AND entity_id LIKE 'notify.%'"));
        assertEquals("true", text("SELECT old_value FROM audit_logs WHERE entity_id = 'notify.due_soon_enabled'"));
        assertEquals("false", text("SELECT new_value FROM audit_logs WHERE entity_id = 'notify.due_soon_enabled'"));
        assertEquals("3", text("SELECT old_value FROM audit_logs WHERE entity_id = 'notify.due_soon_days'"));
        assertEquals("7", text("SELECT new_value FROM audit_logs WHERE entity_id = 'notify.due_soon_days'"));
        assertNull(text("SELECT 1 FROM audit_logs WHERE entity_id = 'notify.overdue_enabled'"), "unchanged: no entry");
    }

    @Test
    void daysAheadForDueSoonMustBeBetweenOneAndFourteen() {
        assertTrue(rejected(withNotifications(current(), true, 0, true, false, true, true)).problems().get(0)
                .contains("between 1 and 14"));
        assertTrue(rejected(withNotifications(current(), true, 15, true, false, true, true)).problems().get(0)
                .contains("between 1 and 14"));
        assertTrue(rejected(withNotifications(current(), true, -1, true, false, true, true)).problems().get(0)
                .contains("between 1 and 14"));
        svc.save(admin, withNotifications(current(), true, 1, true, false, true, true));
        assertEquals(1, current().dueSoonDays());
        svc.save(admin, withNotifications(current(), true, 14, true, false, true, true));
        assertEquals(14, current().dueSoonDays());
    }

    @Test
    void theShortConstructorKeepsNotificationDefaults() {
        Settings s = current();
        Settings shortForm = new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(),
                s.timeFormat());
        assertEquals(s, shortForm);
    }

    // ---- report folder
    Settings withReportFolder(Settings s, String folder) {
        return new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(), s.maxLoanDays(),
                s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(), s.studentIdFormat(),
                s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(), s.timeFormat(),
                s.notifyDueSoon(), s.dueSoonDays(), s.notifyOverdue(), s.notifyLoanEvents(), s.notifyBackup(),
                s.notifyAdminEvents(), s.autoBackup(), s.backupSchedule(), s.backupRetention(), s.backupDirectory(),
                folder);
    }

    @Test
    void theReportFolderIsBlankByDefaultAndCanBeSetAndCleared() throws Exception {
        assertEquals("", current().reportDirectory());
        Path folder = java.nio.file.Files.createDirectory(tmp.resolve("reports-out"));
        svc.save(admin, withReportFolder(current(), folder.toString()));
        assertEquals(folder.toString(), current().reportDirectory());
        svc.save(admin, withReportFolder(current(), ""));
        assertEquals("", current().reportDirectory());
    }

    @Test
    void aReportFolderMustBeAnExistingFullPath() {
        assertTrue(rejected(withReportFolder(current(), tmp.resolve("missing").toString())).problems().get(0)
                .contains("report folder does not exist"));
        assertTrue(rejected(withReportFolder(current(), "relative/folder")).problems().get(0)
                .contains("report folder with the Browse button"));
        assertTrue(rejected(withReportFolder(current(), "x".repeat(600))).problems().get(0)
                .contains("report folder path can be at most"));
    }

    @Test
    void theOlderConstructorKeepsTheReportFolderBlank() {
        Settings s = current();
        Settings older = new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(),
                s.timeFormat(), s.notifyDueSoon(), s.dueSoonDays(), s.notifyOverdue(), s.notifyLoanEvents(),
                s.notifyBackup(), s.notifyAdminEvents(), s.autoBackup(), s.backupSchedule(), s.backupRetention(),
                s.backupDirectory());
        assertEquals("", older.reportDirectory());
    }
}
