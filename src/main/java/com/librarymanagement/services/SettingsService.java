package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.validation.BookRules;
import com.librarymanagement.validation.ValidationException;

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
 * Backup, notification and report settings are added by their own modules.
 */
public class SettingsService {

    public static final int NAME_MAX = 100;
    public static final int INFO_MAX = 500;

    /** All editable settings. Booleans are real booleans here and "true"/"false" in the table. */
    public record Settings(String libraryName, String libraryInfo,
                           int maxActiveLoans, int defaultLoanDays, int maxLoanDays,
                           boolean renewalsEnabled, int maxRenewals, boolean blockWhenOverdue,
                           boolean damagedToMaintenance, String studentIdFormat,
                           int sessionTimeoutMinutes, int maxLoginAttempts, int lockoutMinutes,
                           String dateFormat, String timeFormat) {}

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
                DisplayFormats.DEFAULT_DATE, DisplayFormats.DEFAULT_TIME);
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
                s.dateFormat() == null ? "" : s.dateFormat().trim(), s.timeFormat() == null ? "" : s.timeFormat().trim());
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
        return p;
    }

    private static void range(List<String> problems, String name, int value, int min, int max) {
        if (value < min || value > max) problems.add(name + " must be between " + min + " and " + max + ".");
    }

    private Settings read(Connection c) throws SQLException {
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
                settings.get(c, "app.time_format", d.timeFormat()));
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
        return m;
    }

    private static boolean bool(String raw) {
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
