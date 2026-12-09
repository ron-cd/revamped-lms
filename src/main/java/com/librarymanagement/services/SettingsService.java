package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.validation.BookRules;
import com.librarymanagement.validation.ValidationException;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings an administrator can change: library details, borrowing rules, student ID format, sign-in and session
 * rules, and how dates and times are shown. Every value is validated, saved together or not at all, and each change
 * is written to the audit log with the old and new value. The other services read these settings when they need
 * them, so a change takes effect the next time the rule is used (session length: the next sign-in).
 * Notification, backup and report-folder preferences live here too.
 */
public class SettingsService {

    public static final int NAME_MAX = 100;
    public static final int INFO_MAX = 500;
    public static final int DEFAULT_DUE_SOON_DAYS = 3;
    public static final int DEFAULT_BACKUP_RETENTION = 14;
    public static final int DIRECTORY_MAX = 300;
    public static final List<String> BACKUP_SCHEDULES = List.of("DAILY", "WEEKLY");

    /**
     * All editable settings. Booleans are real booleans here and "true"/"false" in the table.
     * {@code dueSoonDays}: how many days ahead the "books due soon" notification looks.
     * {@code backupSchedule}: DAILY or WEEKLY. {@code backupRetention}: how many automatic backups are kept.
     * {@code backupDirectory}: blank means the application's own backup folder.
     * {@code reportDirectory}: where saved reports go by default; blank means the application's own report folder.
     */
    public record Settings(String libraryName, String libraryInfo,
                           int maxActiveLoans, int defaultLoanDays, int maxLoanDays,
                           boolean renewalsEnabled, int maxRenewals, boolean blockWhenOverdue,
                           boolean damagedToMaintenance, String studentIdFormat,
                           int sessionTimeoutMinutes, int maxLoginAttempts, int lockoutMinutes,
                           String dateFormat, String timeFormat,
                           boolean notifyDueSoon, int dueSoonDays, boolean notifyOverdue, boolean notifyLoanEvents,
                           boolean notifyBackup, boolean notifyAdminEvents,
                           boolean autoBackup, String backupSchedule, int backupRetention, String backupDirectory,
                           String reportDirectory) {

        /** Same settings with the report folder at its default (blank: the application's own folder). */
        public Settings(String libraryName, String libraryInfo,
                        int maxActiveLoans, int defaultLoanDays, int maxLoanDays,
                        boolean renewalsEnabled, int maxRenewals, boolean blockWhenOverdue,
                        boolean damagedToMaintenance, String studentIdFormat,
                        int sessionTimeoutMinutes, int maxLoginAttempts, int lockoutMinutes,
                        String dateFormat, String timeFormat,
                        boolean notifyDueSoon, int dueSoonDays, boolean notifyOverdue, boolean notifyLoanEvents,
                        boolean notifyBackup, boolean notifyAdminEvents,
                        boolean autoBackup, String backupSchedule, int backupRetention, String backupDirectory) {
            this(libraryName, libraryInfo, maxActiveLoans, defaultLoanDays, maxLoanDays, renewalsEnabled, maxRenewals,
                    blockWhenOverdue, damagedToMaintenance, studentIdFormat, sessionTimeoutMinutes, maxLoginAttempts,
                    lockoutMinutes, dateFormat, timeFormat, notifyDueSoon, dueSoonDays, notifyOverdue, notifyLoanEvents,
                    notifyBackup, notifyAdminEvents, autoBackup, backupSchedule, backupRetention, backupDirectory, "");
        }

        /** Same settings with the backup settings at their defaults. */
        public Settings(String libraryName, String libraryInfo,
                        int maxActiveLoans, int defaultLoanDays, int maxLoanDays,
                        boolean renewalsEnabled, int maxRenewals, boolean blockWhenOverdue,
                        boolean damagedToMaintenance, String studentIdFormat,
                        int sessionTimeoutMinutes, int maxLoginAttempts, int lockoutMinutes,
                        String dateFormat, String timeFormat,
                        boolean notifyDueSoon, int dueSoonDays, boolean notifyOverdue, boolean notifyLoanEvents,
                        boolean notifyBackup, boolean notifyAdminEvents) {
            this(libraryName, libraryInfo, maxActiveLoans, defaultLoanDays, maxLoanDays, renewalsEnabled, maxRenewals,
                    blockWhenOverdue, damagedToMaintenance, studentIdFormat, sessionTimeoutMinutes, maxLoginAttempts,
                    lockoutMinutes, dateFormat, timeFormat, notifyDueSoon, dueSoonDays, notifyOverdue, notifyLoanEvents,
                    notifyBackup, notifyAdminEvents, false, "DAILY", DEFAULT_BACKUP_RETENTION, "", "");
        }

        /** Same settings with the notification and backup settings at their defaults. */
        public Settings(String libraryName, String libraryInfo,
                        int maxActiveLoans, int defaultLoanDays, int maxLoanDays,
                        boolean renewalsEnabled, int maxRenewals, boolean blockWhenOverdue,
                        boolean damagedToMaintenance, String studentIdFormat,
                        int sessionTimeoutMinutes, int maxLoginAttempts, int lockoutMinutes,
                        String dateFormat, String timeFormat) {
            this(libraryName, libraryInfo, maxActiveLoans, defaultLoanDays, maxLoanDays, renewalsEnabled, maxRenewals,
                    blockWhenOverdue, damagedToMaintenance, studentIdFormat, sessionTimeoutMinutes, maxLoginAttempts,
                    lockoutMinutes, dateFormat, timeFormat, true, DEFAULT_DUE_SOON_DAYS, true, false, true, true);
        }
    }

    private final DatabaseManager db;
    private final SettingsRepository settings;
    private final AuditRepository audit;

    public SettingsService(DatabaseManager db, SettingsRepository settings, AuditRepository audit) {
        this.db = db;
        this.settings = settings;
        this.audit = audit;
    }

    /** The values the application uses when nothing has been saved yet. */
    public static Settings defaults() {
        return new Settings("School Library", "", CirculationService.DEFAULT_MAX_ACTIVE,
                CirculationService.DEFAULT_LOAN_DAYS, CirculationService.DEFAULT_MAX_LOAN_DAYS,
                false, 1, true, false, StudentIdFormat.DEFAULT, 15, 5, 15,
                DisplayFormats.DEFAULT_DATE, DisplayFormats.DEFAULT_TIME,
                true, DEFAULT_DUE_SOON_DAYS, true, false, true, true,
                false, "DAILY", DEFAULT_BACKUP_RETENTION, "", "");
    }

    public Settings load(Session session) {
        session.require(Permission.SETTINGS_MANAGE);
        return db.inTransactionless(this::read);
    }

    /** The library name for the window title and sidebar. Any signed-in user may read it. */
    public String libraryName() {
        return db.inTransactionless(c -> settings.get(c, "library.name", defaults().libraryName()));
    }

    /** Reads date and time formats and applies them to the whole application (called at start-up). */
    public void applyDisplayFormats() {
        Settings s = db.inTransactionless(this::read);
        DisplayFormats.configure(s.dateFormat(), s.timeFormat());
    }

    /** Validates and saves. Nothing is saved when any value is invalid. */
    public void save(Session session, Settings in) {
        session.require(Permission.SETTINGS_MANAGE);
        if (in == null) throw new ValidationException("There are no settings to save.");
        Settings clean = normalize(in);
        List<String> problems = check(clean);
        if (!problems.isEmpty()) throw new ValidationException(problems);

        db.inTransaction(c -> {
            Map<String, String> before = toMap(read(c));
            Map<String, String> after = toMap(clean);
            for (Map.Entry<String, String> e : after.entrySet()) {
                String old = before.get(e.getKey());
                if (e.getValue().equals(old)) continue;
                settings.set(c, e.getKey(), e.getValue(), session.userId());
                audit.append(c, session.userId(), "SETTING_CHANGED", "setting", e.getKey(),
                        "setting=" + e.getKey(), old, e.getValue());
            }
            return null;
        });
        DisplayFormats.configure(clean.dateFormat(), clean.timeFormat());
    }

    // ------------------------------------------------------------------ internals

    private static Settings normalize(Settings s) {
        return new Settings(BookRules.normalize(s.libraryName()), BookRules.normalizeMultiline(s.libraryInfo()),
                s.maxActiveLoans(), s.defaultLoanDays(), s.maxLoanDays(), s.renewalsEnabled(), s.maxRenewals(),
                s.blockWhenOverdue(), s.damagedToMaintenance(), s.studentIdFormat() == null ? "" : s.studentIdFormat().trim(),
                s.sessionTimeoutMinutes(), s.maxLoginAttempts(), s.lockoutMinutes(),
                s.dateFormat() == null ? "" : s.dateFormat().trim(), s.timeFormat() == null ? "" : s.timeFormat().trim(),
                s.notifyDueSoon(), s.dueSoonDays(), s.notifyOverdue(), s.notifyLoanEvents(), s.notifyBackup(),
                s.notifyAdminEvents(), s.autoBackup(),
                s.backupSchedule() == null ? "" : s.backupSchedule().trim().toUpperCase(java.util.Locale.ROOT),
                s.backupRetention(), s.backupDirectory() == null ? "" : s.backupDirectory().trim(),
                s.reportDirectory() == null ? "" : s.reportDirectory().trim());
    }

    private static List<String> check(Settings s) {
        List<String> p = new ArrayList<>();
        if (s.libraryName().isEmpty()) p.add("Enter the library name.");
        else if (s.libraryName().length() > NAME_MAX) p.add("The library name can be at most " + NAME_MAX + " characters.");
        if (s.libraryInfo().length() > INFO_MAX) p.add("The library information can be at most " + INFO_MAX + " characters.");

        range(p, "Maximum active loans per student", s.maxActiveLoans(), 1, 20);
        range(p, "Default borrowing period (days)", s.defaultLoanDays(), 1, 180);
        range(p, "Longest borrowing period (days)", s.maxLoanDays(), 1, 365);
        if (s.maxLoanDays() < s.defaultLoanDays()) {
            p.add("The longest borrowing period cannot be shorter than the default borrowing period.");
        }
        range(p, "Maximum renewals per loan", s.maxRenewals(), 1, 5);

        try {
            StudentIdFormat.parse(s.studentIdFormat());
        } catch (IllegalArgumentException e) {
            p.add(e.getMessage());
        }

        range(p, "Session timeout (minutes)", s.sessionTimeoutMinutes(), 1, 480);
        range(p, "Failed sign-in attempts before lockout", s.maxLoginAttempts(), 3, 20);
        range(p, "Lockout duration (minutes)", s.lockoutMinutes(), 1, 1440);

        if (!DisplayFormats.DATE_PATTERNS.contains(s.dateFormat())) p.add("Choose one of the listed date formats.");
        if (!DisplayFormats.TIME_PATTERNS.contains(s.timeFormat())) p.add("Choose one of the listed time formats.");

        range(p, "Days ahead for the \"due soon\" notification", s.dueSoonDays(), 1, 14);

        if (!BACKUP_SCHEDULES.contains(s.backupSchedule())) p.add("Choose Daily or Weekly for the backup schedule.");
        range(p, "Number of automatic backups to keep", s.backupRetention(), 1, 365);
        checkFolder(p, "backup", s.backupDirectory());
        checkFolder(p, "report", s.reportDirectory());
        return p;
    }

    /** A blank folder means the application's own folder. Otherwise it must be an existing, writable folder. */
    private static void checkFolder(List<String> problems, String what, String folder) {
        if (folder.isEmpty()) return;
        if (folder.length() > DIRECTORY_MAX) {
            problems.add("The " + what + " folder path can be at most " + DIRECTORY_MAX + " characters.");
            return;
        }
        try {
            Path path = Path.of(folder);
            if (!path.isAbsolute()) {
                problems.add("Choose the " + what + " folder with the Browse button (a full folder path is needed).");
            } else if (!Files.isDirectory(path) || !Files.isWritable(path)) {
                problems.add("The " + what + " folder does not exist or cannot be written to.");
            }
        } catch (InvalidPathException e) {
            problems.add("The " + what + " folder is not a valid folder path.");
        }
    }

    private static void range(List<String> problems, String name, int value, int min, int max) {
        if (value < min || value > max) problems.add(name + " must be between " + min + " and " + max + ".");
    }

    private Settings read(Connection c) throws SQLException {
        return read(settings, c);
    }

    /** Reads every setting, replacing anything missing or out of range by a safe value. */
    static Settings read(SettingsRepository settings, Connection c) throws SQLException {
        Settings d = defaults();
        int defaultDays = clamp(settings.getInt(c, "loan.default_days", d.defaultLoanDays()), 1, 180);
        return new Settings(
                settings.get(c, "library.name", d.libraryName()),
                settings.get(c, "library.info", d.libraryInfo()),
                clamp(settings.getInt(c, "loan.max_active", d.maxActiveLoans()), 1, 20),
                defaultDays,
                Math.max(defaultDays, clamp(settings.getInt(c, "loan.max_days", d.maxLoanDays()), 1, 365)),
                bool(settings.get(c, "loan.renewals_enabled", "false")),
                clamp(settings.getInt(c, "loan.max_renewals", d.maxRenewals()), 1, 5),
                bool(settings.get(c, "loan.block_when_overdue", "true")),
                bool(settings.get(c, "return.damaged_to_maintenance", "false")),
                settings.get(c, "student.id_format", d.studentIdFormat()),
                clamp(settings.getInt(c, "session.timeout_minutes", d.sessionTimeoutMinutes()), 1, 480),
                clamp(settings.getInt(c, "login.max_attempts", d.maxLoginAttempts()), 3, 20),
                clamp(settings.getInt(c, "login.lockout_minutes", d.lockoutMinutes()), 1, 1440),
                settings.get(c, "app.date_format", d.dateFormat()),
                settings.get(c, "app.time_format", d.timeFormat()),
                bool(settings.get(c, "notify.due_soon_enabled", "true")),
                clamp(settings.getInt(c, "notify.due_soon_days", d.dueSoonDays()), 1, 14),
                bool(settings.get(c, "notify.overdue_enabled", "true")),
                bool(settings.get(c, "notify.loan_events_enabled", "false")),
                bool(settings.get(c, "notify.backup_enabled", "true")),
                bool(settings.get(c, "notify.admin_events_enabled", "true")),
                bool(settings.get(c, "backup.auto_enabled", "false")),
                schedule(settings.get(c, "backup.schedule", "DAILY")),
                clamp(settings.getInt(c, "backup.retention_count", d.backupRetention()), 1, 365),
                settings.get(c, "backup.directory", "").trim(),
                settings.get(c, "reports.directory", "").trim());
    }

    private static String schedule(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        return BACKUP_SCHEDULES.contains(s) ? s : "DAILY";
    }

    /** The table keys and their stored text for every editable setting. */
    private static Map<String, String> toMap(Settings s) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("library.name", s.libraryName());
        m.put("library.info", s.libraryInfo());
        m.put("loan.max_active", String.valueOf(s.maxActiveLoans()));
        m.put("loan.default_days", String.valueOf(s.defaultLoanDays()));
        m.put("loan.max_days", String.valueOf(s.maxLoanDays()));
        m.put("loan.renewals_enabled", String.valueOf(s.renewalsEnabled()));
        m.put("loan.max_renewals", String.valueOf(s.maxRenewals()));
        m.put("loan.block_when_overdue", String.valueOf(s.blockWhenOverdue()));
        m.put("return.damaged_to_maintenance", String.valueOf(s.damagedToMaintenance()));
        m.put("student.id_format", s.studentIdFormat());
        m.put("session.timeout_minutes", String.valueOf(s.sessionTimeoutMinutes()));
        m.put("login.max_attempts", String.valueOf(s.maxLoginAttempts()));
        m.put("login.lockout_minutes", String.valueOf(s.lockoutMinutes()));
        m.put("app.date_format", s.dateFormat());
        m.put("app.time_format", s.timeFormat());
        m.put("notify.due_soon_enabled", String.valueOf(s.notifyDueSoon()));
        m.put("notify.due_soon_days", String.valueOf(s.dueSoonDays()));
        m.put("notify.overdue_enabled", String.valueOf(s.notifyOverdue()));
        m.put("notify.loan_events_enabled", String.valueOf(s.notifyLoanEvents()));
        m.put("notify.backup_enabled", String.valueOf(s.notifyBackup()));
        m.put("notify.admin_events_enabled", String.valueOf(s.notifyAdminEvents()));
        m.put("backup.auto_enabled", String.valueOf(s.autoBackup()));
        m.put("backup.schedule", s.backupSchedule());
        m.put("backup.retention_count", String.valueOf(s.backupRetention()));
        m.put("backup.directory", s.backupDirectory());
        m.put("reports.directory", s.reportDirectory());
        return m;
    }

    private static boolean bool(String raw) {
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
