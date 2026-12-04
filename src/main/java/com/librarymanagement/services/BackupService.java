package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BackupRepository;
import com.librarymanagement.database.repositories.BackupRepository.Inspection;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.validation.BusinessRuleException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Backups and restores of the whole database.
 *
 * A backup is one ordinary database file, written while the application keeps running (SQLite's own snapshot, so it
 * is consistent), checked, and only then given its final name. The backup folder is the history: every backup is a
 * file named like {@code library-backup-20261202-111900-manual.db} (the time in the name is UTC).
 *
 * Restoring replaces every record with the contents of a chosen backup. Before anything is touched the file is
 * checked, a safety copy of the current data is saved, and the database is replaced only while nothing else is using
 * it. Backups that were made by an older version of the application are brought up to date first.
 *
 * Automatic backups and the retention limit apply to automatic backups only; manual backups are never deleted here.
 */
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);

    /** How many "before restore" safety copies are kept. */
    public static final int SAFETY_KEEP = 5;

    private static final Pattern NAME = Pattern.compile("library-backup-(\\d{8})-(\\d{6})-(manual|auto|safety)\\.db");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final String TEMP_NAME = "library.restore.tmp";
    private static final String PARTIAL_SUFFIX = ".partial";
    private static final String[] SIDECARS = {"-wal", "-shm", "-journal"};

    public enum BackupKind {
        MANUAL("manual", "Manual"), AUTOMATIC("auto", "Automatic"), SAFETY("safety", "Before restore");

        private final String code;
        private final String label;

        BackupKind(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code()  { return code; }
        public String label() { return label; }

        static BackupKind ofCode(String code) {
            for (BackupKind k : values()) if (k.code.equals(code)) return k;
            throw new IllegalArgumentException(code);
        }
    }

    /** One backup file. {@code created} is the moment in the file name (UTC). */
    public record BackupInfo(String fileName, Path path, BackupKind kind, Instant created, long sizeBytes) {}

    /**
     * What the Backup and Restore screen shows. {@code folderProblem} is empty when the folder can be used.
     * {@code latest} and {@code latestAutomatic} are null when there is none.
     */
    public record Status(Path folder, boolean customFolder, String folderProblem, int backupCount,
                         BackupInfo latest, BackupInfo latestAutomatic,
                         boolean autoEnabled, String schedule, int retention) {}

    public record RestoreResult(String restoredFrom, String safetyBackup) {}

    private final DatabaseManager db;
    private final BackupRepository backups;
    private final MigrationRunner migrations;
    private final AuditRepository audit;
    private final SettingsRepository settings;
    private final Clock clock;
    private final Path dbFile;
    private final Path defaultFolder;

    /** One backup or restore at a time. */
    private final Object lock = new Object();
    private LocalDate lastAutoAttemptDay;

    public BackupService(DatabaseManager db, BackupRepository backups, MigrationRunner migrations,
                         AuditRepository audit, SettingsRepository settings, Clock clock,
                         Path dbFile, Path defaultFolder) {
        this.db = db;
        this.backups = backups;
        this.migrations = migrations;
        this.audit = audit;
        this.settings = settings;
        this.clock = clock;
        this.dbFile = dbFile.toAbsolutePath().normalize();
        this.defaultFolder = defaultFolder.toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ reading

    public Status status(Session session) {
        session.require(Permission.BACKUP_MANAGE);
        Settings prefs = readSettings();
        Path folder = folderFor(prefs);
        String problem = folderProblem(folder);
        List<BackupInfo> all = problem.isEmpty() ? listFiles(folder) : List.of();
        BackupInfo latest = all.isEmpty() ? null : all.get(0);
        BackupInfo latestAuto = all.stream().filter(b -> b.kind() == BackupKind.AUTOMATIC).findFirst().orElse(null);
        return new Status(folder, !prefs.backupDirectory().isBlank(), problem, all.size(), latest, latestAuto,
                prefs.autoBackup(), prefs.backupSchedule(), prefs.backupRetention());
    }

    /** Backups, newest first. */
    public PageResult<BackupInfo> list(Session session, int offset, int limit) {
        session.require(Permission.BACKUP_MANAGE);
        Path folder = folderFor(readSettings());
        List<BackupInfo> all = listFiles(folder);
        int from = Math.min(Math.max(offset, 0), all.size());
        int to = Math.min(from + Math.max(limit, 0), all.size());
        return new PageResult<>(new ArrayList<>(all.subList(from, to)), all.size());
    }

    // ------------------------------------------------------------------ creating

    /** Saves a backup now. @return the new backup */
    public BackupInfo backupNow(Session session) {
        session.require(Permission.BACKUP_MANAGE);
        return createBackup(BackupKind.MANUAL, session.userId(), "Manual backup");
    }

    /**
     * Makes an automatic backup if automatic backups are on and one is due. Called by the application, not by a
     * person, so it needs no session. It never throws: a failure is logged and recorded for the administrators.
     * It tries at most once per calendar day while the application runs, so a missing drive is reported once, not
     * every half hour.
     *
     * @return the new backup, or empty when none was needed or it failed
     */
    public Optional<BackupInfo> runScheduledBackupIfDue() {
        synchronized (lock) {
            try {
                Settings prefs = readSettings();
                if (!prefs.autoBackup()) return Optional.empty();
                LocalDate today = today();
                if (today.equals(lastAutoAttemptDay)) return Optional.empty();
                Path folder = folderFor(prefs);
                BackupInfo newest = folderProblem(folder).isEmpty()
                        ? listFiles(folder).stream().filter(b -> b.kind() == BackupKind.AUTOMATIC).findFirst().orElse(null)
                        : null;
                if (!isDue(prefs.backupSchedule(), newest, today)) return Optional.empty();
                lastAutoAttemptDay = today;
                return Optional.of(createBackup(BackupKind.AUTOMATIC, null, "Automatic backup"));
            } catch (RuntimeException e) {
                log.warn("Scheduled backup did not complete: {}", e.toString());
                return Optional.empty();
            }
        }
    }

    /** Whether the newest automatic backup is old enough that another is due. Uses calendar days on this computer. */
    private boolean isDue(String schedule, BackupInfo newestAutomatic, LocalDate today) {
        if (newestAutomatic == null) return true;
        LocalDate last = LocalDate.ofInstant(newestAutomatic.created(), ZoneId.systemDefault());
        return "WEEKLY".equals(schedule) ? !last.plusDays(7).isAfter(today) : last.isBefore(today);
    }

    private BackupInfo createBackup(BackupKind kind, Long userId, String what) {
        synchronized (lock) {
            Path partial = null;
            try {
                Settings prefs = readSettings();
                Path folder = usableFolder(prefs);
                deleteStalePartials(folder);
                Path target = uniqueTarget(folder, kind);
                partial = folder.resolve(target.getFileName() + PARTIAL_SUFFIX);
                Files.deleteIfExists(partial);

                Path snapshot = partial;
                db.inTransactionless(c -> {
                    backups.snapshot(c, snapshot);
                    return null;
                });
                Inspection check = backups.inspect(partial, migrations.latestVersion());
                deleteSidecars(partial);
                if (!check.ok()) {
                    throw new BusinessRuleException("The backup was written but did not pass the check: " + check.problem());
                }
                move(partial, target);
                BackupInfo info = describe(target);
                record(userId, "BACKUP_COMPLETED", info.fileName(), what + " saved: " + info.fileName()
                        + " (" + humanSize(info.sizeBytes()) + ").");
                prune(folder, prefs);
                return info;
            } catch (BusinessRuleException e) {
                cleanPartial(partial);
                recordFailure(userId, "BACKUP_FAILED", what + " failed. " + e.getMessage());
                throw e;
            } catch (RuntimeException | IOException e) {
                log.error("{} failed", what, e);
                cleanPartial(partial);
                recordFailure(userId, "BACKUP_FAILED", what + " failed. The backup folder may be full, disconnected or "
                        + "read-only. Nothing was changed.");
                throw new BusinessRuleException("The backup could not be saved. Check that the backup folder exists, "
                        + "is connected and has free space, then try again.");
            }
        }
    }

    // ------------------------------------------------------------------ checking and restoring

    /** Checks a backup file without changing anything. */
    public Inspection verify(Session session, Path file) {
        session.require(Permission.BACKUP_MANAGE);
        synchronized (lock) {
            Path temp = tempFile();
            try {
                copy(file, temp);
                return backups.inspect(temp, migrations.latestVersion());
            } catch (IOException e) {
                return new Inspection(false, "The file could not be read.", 0);
            } finally {
                deleteWithSidecars(temp);
            }
        }
    }

    /**
     * Replaces all data with the contents of a backup. Nothing is changed unless the backup passes every check and a
     * safety copy of the current data has been saved. Everyone must sign in again afterwards.
     */
    public RestoreResult restore(Session session, Path source) {
        session.require(Permission.BACKUP_MANAGE);
        synchronized (lock) {
            String actor = session.fullName() + " (" + session.username() + ")";
            String name = source.getFileName() == null ? "a backup" : source.getFileName().toString();
            Path temp = tempFile();
            try {
                if (Files.exists(source) && Files.isSameFile(source, dbFile)) {
                    throw new BusinessRuleException("That is the database the application is using now, not a backup.");
                }
                copy(source, temp);
                Inspection check = backups.inspect(temp, migrations.latestVersion());
                if (!check.ok()) throw new BusinessRuleException("This file cannot be restored. " + check.problem());
                prepareCopy(temp, check);
                return db.exclusive(() -> swap(actor, name, temp));
            } catch (BusinessRuleException e) {
                recordFailure(session.userId(), "RESTORE_FAILED", "Restoring " + name + " failed. " + e.getMessage());
                throw e;
            } catch (IOException | RuntimeException e) {
                log.error("Restore of {} failed", name, e);
                recordFailure(session.userId(), "RESTORE_FAILED", "Restoring " + name + " failed. Your current data was not changed.");
                throw new BusinessRuleException("The restore could not be completed and your current data was not changed.");
            } finally {
                deleteWithSidecars(temp);
            }
        }
    }

    /** Brings an older backup up to date and makes the copy a single self-contained file. Works on the copy only. */
    private void prepareCopy(Path temp, Inspection check) throws IOException {
        DatabaseManager copyDb = new DatabaseManager(temp);
        if (check.schemaVersion() < migrations.latestVersion()) {
            migrations.forDatabase(copyDb).migrate();
        }
        try {
            copyDb.inTransactionless(c -> {
                backups.checkpoint(c);
                return null;
            });
        } catch (RuntimeException e) {
            throw new IOException("Could not prepare the restored copy", e);
        }
        Inspection again = backups.inspect(temp, migrations.latestVersion());
        if (!again.ok()) throw new BusinessRuleException("This file cannot be restored. " + again.problem());
        deleteSidecars(temp);
    }

    /** Runs while no other database work is running. */
    private RestoreResult swap(String actor, String name, Path temp) {
        BackupInfo safety = createBackupBeforeRestore();
        try {
            db.inTransactionless(c -> {
                backups.checkpoint(c); // everything committed so far is now inside library.db itself
                return null;
            });
            deleteSidecars(dbFile);
            move(temp, dbFile);
        } catch (IOException | RuntimeException e) {
            log.error("Could not replace the database", e);
            throw new BusinessRuleException("The restore could not be completed and your current data was not changed.");
        }
        try {
            db.inTransaction(c -> {
                audit.append(c, null, "RESTORE_COMPLETED", "backup", name,
                        "Database restored from " + name + " by " + actor + ". A copy of the previous data was saved as "
                                + safety.fileName() + ".");
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Restore finished but could not be written to the audit log: {}", e.toString());
        }
        return new RestoreResult(name, safety.fileName());
    }

    private BackupInfo createBackupBeforeRestore() {
        try {
            return createBackup(BackupKind.SAFETY, null, "Safety copy before restore");
        } catch (BusinessRuleException e) {
            throw new BusinessRuleException("A safety copy of the current data could not be saved, so nothing was "
                    + "restored. " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ files and folders

    private Settings readSettings() {
        return db.inTransactionless(c -> SettingsService.read(settings, c));
    }

    private Path folderFor(Settings prefs) {
        String custom = prefs.backupDirectory();
        return custom.isBlank() ? defaultFolder : Path.of(custom).toAbsolutePath().normalize();
    }

    /** Empty when the folder can be used for backups, otherwise a message for the administrator. */
    private String folderProblem(Path folder) {
        Path dbFolder = dbFile.getParent();
        if (folder.equals(dbFolder)) {
            return "The backup folder cannot be the folder that holds the live database. Choose another folder in System Settings.";
        }
        if (folder.equals(defaultFolder)) {
            try {
                Files.createDirectories(folder);
            } catch (IOException e) {
                return "The backup folder could not be created.";
            }
        }
        if (!Files.isDirectory(folder)) {
            return "The backup folder cannot be found. If it is on a USB disk or network drive, connect it, "
                    + "or choose another folder in System Settings.";
        }
        if (!Files.isWritable(folder)) return "The backup folder cannot be written to.";
        return "";
    }

    private Path usableFolder(Settings prefs) {
        Path folder = folderFor(prefs);
        String problem = folderProblem(folder);
        if (!problem.isEmpty()) throw new BusinessRuleException(problem);
        return folder;
    }

    /** Backups in the folder, newest first. A missing folder has none. */
    private List<BackupInfo> listFiles(Path folder) {
        if (!Files.isDirectory(folder)) return List.of();
        List<BackupInfo> found = new ArrayList<>();
        try (Stream<Path> files = Files.list(folder)) {
            files.filter(Files::isRegularFile).forEach(p -> {
                try {
                    found.add(describe(p));
                } catch (IOException | RuntimeException ignored) {
                    // not one of our files (or unreadable): leave it alone
                }
            });
        } catch (IOException e) {
            log.warn("Could not list the backup folder: {}", e.toString());
            return List.of();
        }
        found.sort(Comparator.comparing(BackupInfo::created).thenComparing(BackupInfo::fileName).reversed());
        return found;
    }

    /** @throws IllegalArgumentException when the name is not a backup name */
    private static BackupInfo describe(Path file) throws IOException {
        Matcher m = NAME.matcher(file.getFileName().toString());
        if (!m.matches()) throw new IllegalArgumentException("Not a backup file");
        LocalDateTime time = LocalDateTime.parse(m.group(1) + "-" + m.group(2), STAMP);
        return new BackupInfo(file.getFileName().toString(), file, BackupKind.ofCode(m.group(3)),
                time.toInstant(ZoneOffset.UTC), Files.size(file));
    }

    private Path uniqueTarget(Path folder, BackupKind kind) {
        Instant at = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        while (true) {
            String name = "library-backup-" + STAMP.format(LocalDateTime.ofInstant(at, ZoneOffset.UTC))
                    + "-" + kind.code() + ".db";
            Path target = folder.resolve(name);
            if (!Files.exists(target) && !Files.exists(folder.resolve(name + PARTIAL_SUFFIX))) return target;
            at = at.plusSeconds(1);
        }
    }

    /** Keeps the newest automatic backups (the retention setting) and the newest few safety copies. */
    private void prune(Path folder, Settings prefs) {
        List<BackupInfo> all = listFiles(folder);
        removeBeyond(all, BackupKind.AUTOMATIC, prefs.backupRetention());
        removeBeyond(all, BackupKind.SAFETY, SAFETY_KEEP);
    }

    private void removeBeyond(List<BackupInfo> newestFirst, BackupKind kind, int keep) {
        int seen = 0;
        for (BackupInfo b : newestFirst) {
            if (b.kind() != kind) continue;
            if (++seen > keep) {
                try {
                    Files.deleteIfExists(b.path());
                } catch (IOException e) {
                    log.warn("Could not remove the old backup {}: {}", b.fileName(), e.toString());
                }
            }
        }
    }

    private void deleteStalePartials(Path folder) {
        try (Stream<Path> files = Files.list(folder)) {
            files.filter(p -> p.getFileName().toString().endsWith(PARTIAL_SUFFIX)).forEach(this::cleanPartial);
        } catch (IOException e) {
            log.warn("Could not look for unfinished backups: {}", e.toString());
        }
    }

    private void cleanPartial(Path partial) {
        if (partial == null) return;
        deleteWithSidecars(partial);
    }

    private Path tempFile() {
        return dbFile.resolveSibling(TEMP_NAME);
    }

    private static void copy(Path from, Path to) throws IOException {
        deleteWithSidecars(to);
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteWithSidecars(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Could not delete {}: {}", file.getFileName(), e.toString());
        }
        deleteSidecars(file);
    }

    private static void deleteSidecars(Path file) {
        for (String suffix : SIDECARS) {
            try {
                Files.deleteIfExists(file.resolveSibling(file.getFileName() + suffix));
            } catch (IOException e) {
                log.warn("Could not delete {}{}: {}", file.getFileName(), suffix, e.toString());
            }
        }
    }

    // ------------------------------------------------------------------ audit

    /** Writes the success entry. A problem here must never turn a finished backup into a failure. */
    private void record(Long userId, String action, String entity, String details) {
        try {
            db.inTransaction(c -> {
                audit.append(c, userId, action, "backup", entity, details);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Could not write {} to the audit log: {}", action, e.toString());
        }
    }

    private void recordFailure(Long userId, String action, String details) {
        try {
            db.inTransaction(c -> {
                audit.append(c, userId, action, "backup", null, details);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Could not write {} to the audit log: {}", action, e.toString());
        }
    }

    // ------------------------------------------------------------------ helpers

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
    }

    /** For example "1.4 MB". */
    public static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }
}
