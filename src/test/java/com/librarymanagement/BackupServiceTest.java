package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BackupRepository;
import com.librarymanagement.database.repositories.BackupRepository.Inspection;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.UserRepository;
import com.librarymanagement.security.AuthorizationException;
import com.librarymanagement.security.PasswordHasher;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.BackupService;
import com.librarymanagement.services.BackupService.BackupInfo;
import com.librarymanagement.services.BackupService.BackupKind;
import com.librarymanagement.services.BackupService.RestoreResult;
import com.librarymanagement.services.BackupService.Status;
import com.librarymanagement.services.PageResult;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class BackupServiceTest {

    /** A clock the test can move. */
    static final class MovableClock extends Clock {
        Instant now = Instant.parse("2026-11-23T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void plus(Duration d) { now = now.plus(d); }
    }

    static final String PW = "Str0ngPassw0rd";

    @TempDir Path tmp;
    Path dbFile;
    Path backupDir;
    DatabaseManager db;
    MigrationRunner migrations;
    MovableClock clock;
    BackupService svc;
    SettingsService settingsSvc;
    StudentService students;
    Session admin;
    Session librarian;
    Session assistant;

    @BeforeEach
    void setUp() throws IOException {
        Path dbDir = Files.createDirectories(tmp.resolve("database"));
        backupDir = Files.createDirectories(tmp.resolve("backups"));
        dbFile = dbDir.resolve("library.db");
        db = new DatabaseManager(dbFile);
        migrations = new MigrationRunner(db);
        migrations.migrate();
        clock = new MovableClock();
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
        settingsSvc = new SettingsService(db, new SettingsRepository(), audit);
        svc = new BackupService(db, new BackupRepository(), migrations, audit, new SettingsRepository(), clock,
                dbFile, backupDir);
    }

    // ---- helpers

    int count(String sql, Object... args) {
        return db.inTransactionless(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
            }
        });
    }

    void addStudent(String first, String last) {
        students.create(admin, new StudentInput("", first, "M", last, "STEM", "Grade 11", "A", ""));
    }

    int studentCount() {
        return count("SELECT COUNT(*) FROM students");
    }

    void saveBackupSettings(boolean auto, String schedule, int keep, String folder) {
        Settings s = settingsSvc.load(admin);
        settingsSvc.save(admin, new Settings(s.libraryName(), s.libraryInfo(), s.maxActiveLoans(), s.defaultLoanDays(),
                s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(), s.blockWhenOverdue(), s.damagedToMaintenance(),
                s.studentIdFormat(), s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(), s.dateFormat(),
                s.timeFormat(), s.notifyDueSoon(), s.dueSoonDays(), s.notifyOverdue(), s.notifyLoanEvents(),
                s.notifyBackup(), s.notifyAdminEvents(), auto, schedule, keep, folder));
    }

    List<String> names(Path folder) throws IOException {
        try (var files = Files.list(folder)) {
            return files.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    int backupsOfKind(BackupKind kind) {
        return (int) svc.list(admin, 0, 1000).items().stream().filter(b -> b.kind() == kind).count();
    }

    /** Runs SQL against a copy of a database file with a plain connection. */
    void edit(Path file, String... statements) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
             Statement st = c.createStatement()) {
            for (String sql : statements) st.execute(sql);
        }
    }

    int countIn(Path file, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    Path outsideCopyOf(BackupInfo b, String name) throws IOException {
        Path other = Files.createDirectories(tmp.resolve("elsewhere")).resolve(name);
        Files.copy(b.path(), other);
        return other;
    }

    // ---- creating backups

    @Test
    void manualBackupCreatesACheckedFileWithAReadableName() throws Exception {
        BackupInfo b = svc.backupNow(admin);
        assertEquals("library-backup-20261123-120000-manual.db", b.fileName());
        assertEquals(BackupKind.MANUAL, b.kind());
        assertEquals(Instant.parse("2026-11-23T12:00:00Z"), b.created());
        assertTrue(Files.isRegularFile(b.path()));
        assertTrue(b.sizeBytes() > 0);
        assertEquals(List.of(b.fileName()), names(backupDir)); // no leftovers (partial, journal, wal)
        assertTrue(svc.verify(admin, b.path()).ok());
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'BACKUP_COMPLETED' AND user_id = ?",
                admin.userId()));
    }

    @Test
    void theBackupHoldsTheDataThatExistedWhenItWasMade() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        addStudent("Ben", "Reyes");
        assertEquals(1, countIn(b.path(), "SELECT COUNT(*) FROM students"));
        assertEquals(2, studentCount());
    }

    @Test
    void twoBackupsInTheSameSecondGetDifferentNames() {
        BackupInfo a = svc.backupNow(admin);
        BackupInfo b = svc.backupNow(admin);
        assertNotEquals(a.fileName(), b.fileName());
        assertEquals(2, svc.list(admin, 0, 10).total());
    }

    @Test
    void anUnfinishedBackupFromAnEarlierCrashIsCleanedUp() throws Exception {
        Path stale = backupDir.resolve("library-backup-20261101-080000-manual.db.partial");
        Files.writeString(stale, "half written");
        svc.backupNow(admin);
        assertFalse(Files.exists(stale));
        assertEquals(1, svc.list(admin, 0, 10).total());
    }

    @Test
    void filesThatAreNotBackupsAreIgnoredAndNeverDeleted() throws Exception {
        Path note = backupDir.resolve("notes.txt");
        Files.writeString(note, "keep me");
        svc.backupNow(admin);
        assertEquals(1, svc.list(admin, 0, 10).total());
        assertTrue(Files.exists(note));
    }

    @Test
    void historyIsNewestFirstAndPaged() {
        for (int i = 0; i < 5; i++) {
            svc.backupNow(admin);
            clock.plus(Duration.ofMinutes(1));
        }
        PageResult<BackupInfo> first = svc.list(admin, 0, 2);
        PageResult<BackupInfo> last = svc.list(admin, 4, 2);
        assertEquals(5, first.total());
        assertEquals(2, first.items().size());
        assertEquals(1, last.items().size());
        assertTrue(first.items().get(0).created().isAfter(first.items().get(1).created()));
        assertTrue(last.items().get(0).created().isBefore(first.items().get(1).created()));
        assertTrue(svc.list(admin, 50, 2).items().isEmpty());
    }

    // ---- folders

    @Test
    void aCustomFolderIsUsed() throws Exception {
        Path usb = Files.createDirectories(tmp.resolve("usb"));
        saveBackupSettings(false, "DAILY", 14, usb.toString());
        BackupInfo b = svc.backupNow(admin);
        assertEquals(usb.toAbsolutePath().normalize(), b.path().getParent());
        assertTrue(names(backupDir).isEmpty());
        Status s = svc.status(admin);
        assertTrue(s.customFolder());
        assertEquals("", s.folderProblem());
        assertEquals(1, s.backupCount());
    }

    @Test
    void aMissingFolderIsReportedAndTheFailureIsRecorded() throws Exception {
        Path usb = Files.createDirectories(tmp.resolve("usb"));
        saveBackupSettings(false, "DAILY", 14, usb.toString());
        Files.delete(usb); // the drive was unplugged
        assertFalse(svc.status(admin).folderProblem().isEmpty());
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> svc.backupNow(admin));
        assertTrue(e.getMessage().contains("cannot be found"));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'BACKUP_FAILED'"));
        assertTrue(svc.list(admin, 0, 10).items().isEmpty());
    }

    @Test
    void theLiveDatabaseFolderIsNotAcceptedAsABackupFolder() {
        saveBackupSettings(false, "DAILY", 14, dbFile.getParent().toString());
        assertFalse(svc.status(admin).folderProblem().isEmpty());
        assertThrows(BusinessRuleException.class, () -> svc.backupNow(admin));
    }

    @Test
    void settingsRejectAnUnusableBackupFolderAndBadValues() {
        assertThrows(ValidationException.class, () -> saveBackupSettings(false, "DAILY", 14, "relative/folder"));
        assertThrows(ValidationException.class,
                () -> saveBackupSettings(false, "DAILY", 14, tmp.resolve("does-not-exist").toString()));
        assertThrows(ValidationException.class, () -> saveBackupSettings(false, "HOURLY", 14, ""));
        assertThrows(ValidationException.class, () -> saveBackupSettings(false, "DAILY", 0, ""));
        assertThrows(ValidationException.class, () -> saveBackupSettings(false, "DAILY", 366, ""));
    }

    @Test
    void backupSettingsAreSavedAndLoaded() {
        saveBackupSettings(true, "WEEKLY", 30, "");
        Settings s = settingsSvc.load(admin);
        assertTrue(s.autoBackup());
        assertEquals("WEEKLY", s.backupSchedule());
        assertEquals(30, s.backupRetention());
        assertEquals("", s.backupDirectory());
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'SETTING_CHANGED' "
                + "AND details LIKE '%backup.schedule%'"));
    }

    // ---- retention

    @Test
    void retentionRemovesOldAutomaticBackupsButNeverManualOnes() {
        saveBackupSettings(true, "DAILY", 2, "");
        svc.backupNow(admin);
        for (int i = 0; i < 4; i++) {
            clock.plus(Duration.ofDays(1));
            assertTrue(svc.runScheduledBackupIfDue().isPresent());
        }
        assertEquals(2, backupsOfKind(BackupKind.AUTOMATIC));
        assertEquals(1, backupsOfKind(BackupKind.MANUAL));
        // the two newest automatic backups are the ones kept
        List<BackupInfo> auto = svc.list(admin, 0, 100).items().stream()
                .filter(b -> b.kind() == BackupKind.AUTOMATIC).toList();
        assertEquals(Instant.parse("2026-11-27T12:00:00Z"), auto.get(0).created());
        assertEquals(Instant.parse("2026-11-26T12:00:00Z"), auto.get(1).created());
    }

    @Test
    void manualBackupsAreNotCountedAgainstTheAutomaticLimit() {
        saveBackupSettings(true, "DAILY", 1, "");
        for (int i = 0; i < 3; i++) {
            svc.backupNow(admin);
            clock.plus(Duration.ofSeconds(5));
        }
        assertEquals(3, backupsOfKind(BackupKind.MANUAL));
    }

    // ---- schedule

    @Test
    void nothingHappensWhileAutomaticBackupsAreOff() {
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        assertEquals(0, svc.list(admin, 0, 10).total());
    }

    @Test
    void dailyBackupRunsOncePerCalendarDay() {
        saveBackupSettings(true, "DAILY", 14, "");
        Optional<BackupInfo> first = svc.runScheduledBackupIfDue();
        assertTrue(first.isPresent());
        assertEquals(BackupKind.AUTOMATIC, first.get().kind());
        assertTrue(first.get().fileName().endsWith("-auto.db"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'BACKUP_COMPLETED' AND user_id IS NOT NULL"));
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        clock.plus(Duration.ofMinutes(30)); // later the same day (in any time zone)
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        clock.plus(Duration.ofDays(1));
        assertTrue(svc.runScheduledBackupIfDue().isPresent());
        assertEquals(2, backupsOfKind(BackupKind.AUTOMATIC));
    }

    @Test
    void weeklyBackupWaitsSevenDays() {
        saveBackupSettings(true, "WEEKLY", 14, "");
        assertTrue(svc.runScheduledBackupIfDue().isPresent());
        for (int day = 1; day <= 6; day++) {
            clock.plus(Duration.ofDays(1));
            assertFalse(svc.runScheduledBackupIfDue().isPresent(), "day " + day);
        }
        clock.plus(Duration.ofDays(1));
        assertTrue(svc.runScheduledBackupIfDue().isPresent());
    }

    @Test
    void aManualBackupDoesNotCountAsTheAutomaticOne() {
        saveBackupSettings(true, "DAILY", 14, "");
        svc.backupNow(admin);
        assertTrue(svc.runScheduledBackupIfDue().isPresent());
    }

    @Test
    void aFailedScheduledBackupIsRecordedOnceAndNotRetriedTheSameDay() throws Exception {
        Path usb = Files.createDirectories(tmp.resolve("usb"));
        saveBackupSettings(true, "DAILY", 14, usb.toString());
        Files.delete(usb);
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        clock.plus(Duration.ofMinutes(30));
        assertFalse(svc.runScheduledBackupIfDue().isPresent());
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'BACKUP_FAILED' AND user_id IS NULL"));
        // the drive is back the next day: the backup is made
        Files.createDirectories(usb);
        clock.plus(Duration.ofDays(1));
        assertTrue(svc.runScheduledBackupIfDue().isPresent());
    }

    // ---- permissions

    @Test
    void onlyAdministratorsMayUseBackupAndRestore() throws Exception {
        BackupInfo b = svc.backupNow(admin);
        for (Session s : new Session[]{librarian, assistant}) {
            assertThrows(AuthorizationException.class, () -> svc.status(s));
            assertThrows(AuthorizationException.class, () -> svc.list(s, 0, 10));
            assertThrows(AuthorizationException.class, () -> svc.backupNow(s));
            assertThrows(AuthorizationException.class, () -> svc.verify(s, b.path()));
            assertThrows(AuthorizationException.class, () -> svc.restore(s, b.path()));
        }
        assertEquals(1, svc.list(admin, 0, 10).total());
    }

    // ---- verifying

    @Test
    void verifyAcceptsABackupAndRejectsOtherFiles() throws Exception {
        BackupInfo b = svc.backupNow(admin);
        assertTrue(svc.verify(admin, b.path()).ok());

        Path text = tmp.resolve("notes.db");
        Files.writeString(text, "this is not a database, just some text that is long enough to look like a file");
        Inspection notDb = svc.verify(admin, text);
        assertFalse(notDb.ok());
        assertFalse(notDb.problem().isEmpty());

        Path empty = tmp.resolve("empty.db");
        Files.write(empty, new byte[0]);
        assertFalse(svc.verify(admin, empty).ok());

        assertFalse(svc.verify(admin, tmp.resolve("missing.db")).ok());

        Path other = tmp.resolve("other.db");
        edit(other, "CREATE TABLE something (id INTEGER)");
        assertFalse(svc.verify(admin, other).ok());

        assertFalse(Files.exists(dbFile.resolveSibling("library.restore.tmp")), "temporary copy removed");
        assertEquals(0, studentCount()); // the live data was never touched
    }

    @Test
    void verifyRejectsABackupFromANewerVersionOrWithoutAdministrator() throws Exception {
        BackupInfo b = svc.backupNow(admin);

        Path newer = outsideCopyOf(b, "newer.db");
        edit(newer, "INSERT INTO schema_migrations(version, description, checksum) VALUES (99, 'future', 'x')");
        Inspection n = svc.verify(admin, newer);
        assertFalse(n.ok());
        assertTrue(n.problem().contains("newer version"));

        Path noAdmin = outsideCopyOf(b, "noadmin.db");
        edit(noAdmin, "UPDATE users SET is_active = 0");
        Inspection a = svc.verify(admin, noAdmin);
        assertFalse(a.ok());
        assertTrue(a.problem().contains("administrator"));
    }

    @Test
    void verifyRejectsADamagedFile() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        Path damaged = outsideCopyOf(b, "damaged.db");
        byte[] bytes = Files.readAllBytes(damaged);
        for (int i = 4096; i < bytes.length && i < 4096 + 2048; i++) bytes[i] = (byte) 0xFF; // overwrite whole pages
        Files.write(damaged, bytes);
        assertFalse(svc.verify(admin, damaged).ok());
    }

    // ---- restoring

    @Test
    void restoreReplacesTheDataAndSavesASafetyCopyFirst() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        addStudent("Ben", "Reyes");
        addStudent("Cara", "Lim");
        assertEquals(3, studentCount());
        clock.plus(Duration.ofMinutes(5));

        RestoreResult r = svc.restore(admin, b.path());

        assertEquals(b.fileName(), r.restoredFrom());
        assertEquals(1, studentCount());
        // the safety copy holds what was there before (all three students) and is itself a valid backup
        Path safety = backupDir.resolve(r.safetyBackup());
        assertTrue(r.safetyBackup().endsWith("-safety.db"));
        assertEquals(3, countIn(safety, "SELECT COUNT(*) FROM students"));
        assertTrue(svc.verify(admin, safety).ok());
        // the restore is recorded inside the restored data, without a user id (that user may not exist there)
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'RESTORE_COMPLETED' AND user_id IS NULL "
                + "AND details LIKE '%Admin (admin)%'"));
        // no stray files and the database keeps working
        assertFalse(Files.exists(dbFile.resolveSibling("library.restore.tmp")));
        addStudent("Dan", "Uy");
        assertEquals(2, studentCount());
    }

    @Test
    void aRestoredDatabaseCanBeRestoredBackToTheSafetyCopy() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        addStudent("Ben", "Reyes");
        clock.plus(Duration.ofMinutes(1));
        RestoreResult r = svc.restore(admin, b.path());
        assertEquals(1, studentCount());
        clock.plus(Duration.ofMinutes(1));
        svc.restore(admin, backupDir.resolve(r.safetyBackup())); // undo the restore
        assertEquals(2, studentCount());
    }

    @Test
    void restoreFromAFileOutsideTheBackupFolderWorks() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        Path outside = outsideCopyOf(b, "from-usb.db");
        addStudent("Ben", "Reyes");
        clock.plus(Duration.ofMinutes(1));
        svc.restore(admin, outside);
        assertEquals(1, studentCount());
        assertTrue(Files.exists(outside), "the chosen file is never changed or removed");
    }

    @Test
    void restoreRefusesBadFilesAndChangesNothing() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        Path text = tmp.resolve("text.db");
        Files.writeString(text, "not a database at all, only words, repeated again and again and again and again");
        Path other = tmp.resolve("other.db");
        edit(other, "CREATE TABLE something (id INTEGER)");
        Path newer = outsideCopyOf(b, "newer.db");
        edit(newer, "INSERT INTO schema_migrations(version, description, checksum) VALUES (99, 'future', 'x')");
        addStudent("Ben", "Reyes");
        int backupsBefore = svc.list(admin, 0, 100).total();

        for (Path bad : new Path[]{text, other, newer, tmp.resolve("missing.db")}) {
            assertThrows(BusinessRuleException.class, () -> svc.restore(admin, bad));
        }

        assertEquals(2, studentCount());
        assertEquals(backupsBefore, svc.list(admin, 0, 100).total(), "no safety copy for a restore that never started");
        assertEquals(4, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'RESTORE_FAILED'"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'RESTORE_COMPLETED'"));
        assertFalse(Files.exists(dbFile.resolveSibling("library.restore.tmp")));
    }

    @Test
    void restoreRefusesTheLiveDatabaseItself() {
        assertThrows(BusinessRuleException.class, () -> svc.restore(admin, dbFile));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'RESTORE_FAILED'"));
    }

    @Test
    void anOlderBackupIsBroughtUpToDateBeforeItIsUsed() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        Path old = outsideCopyOf(b, "old.db");
        // make it look like a backup from before migration V002
        edit(old, "DROP INDEX ix_notifications_type",
                "ALTER TABLE notifications DROP COLUMN state_key",
                "DELETE FROM schema_migrations WHERE version = 2");
        assertEquals(1, svc.verify(admin, old).schemaVersion());
        addStudent("Ben", "Reyes");
        clock.plus(Duration.ofMinutes(1));

        svc.restore(admin, old);

        assertEquals(1, studentCount());
        assertEquals(migrations.latestVersion(), migrations.currentVersion());
        assertEquals(0, count("SELECT COUNT(*) FROM notifications WHERE state_key IS NOT NULL")); // the column exists again
    }

    @Test
    void safetyCopiesAreLimitedButOtherBackupsAreKept() {
        BackupInfo b = svc.backupNow(admin);
        for (int i = 0; i < BackupService.SAFETY_KEEP + 2; i++) {
            clock.plus(Duration.ofMinutes(1));
            svc.restore(admin, b.path());
        }
        assertEquals(BackupService.SAFETY_KEEP, backupsOfKind(BackupKind.SAFETY));
        assertEquals(1, backupsOfKind(BackupKind.MANUAL));
    }

    @Test
    void aRestoreFailsCleanlyWhenTheSafetyCopyCannotBeSaved() throws Exception {
        addStudent("Ana", "Cruz");
        BackupInfo b = svc.backupNow(admin);
        Path outside = outsideCopyOf(b, "from-usb.db");
        addStudent("Ben", "Reyes");
        // make the backup folder unusable: it now points at the live database folder
        saveBackupSettings(false, "DAILY", 14, dbFile.getParent().toString());
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> svc.restore(admin, outside));
        assertTrue(e.getMessage().contains("safety copy"));
        assertEquals(2, studentCount());
    }

    // ---- the gate that lets a restore run alone

    @Test
    void exclusiveWorkRunsWhileOtherDatabaseWorkWaits() throws Exception {
        AtomicBoolean otherFinished = new AtomicBoolean(false);
        Thread other = new Thread(() -> {
            db.inTransaction(c -> null);
            otherFinished.set(true);
        });
        db.exclusive(() -> {
            other.start();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertFalse(otherFinished.get(), "other work must wait for the exclusive work");
            return null;
        });
        other.join(5000);
        assertTrue(otherFinished.get());
    }

    @Test
    void exclusiveWorkMayUseTheDatabaseItself() {
        int n = db.exclusive(() -> count("SELECT COUNT(*) FROM users"));
        assertEquals(3, n);
    }

    // ---- small things

    @Test
    void sizesAreShownInPlainUnits() {
        assertEquals("512 B", BackupService.humanSize(512));
        assertEquals("1.5 KB", BackupService.humanSize(1536));
        assertEquals("2.0 MB", BackupService.humanSize(2L * 1024 * 1024));
    }
}
