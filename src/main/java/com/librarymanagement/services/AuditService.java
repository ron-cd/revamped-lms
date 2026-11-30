package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.AuditRepository.AuditRow;
import com.librarymanagement.database.repositories.AuditRepository.Query;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.utils.Csv;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Read-only access to the audit log for administrators. Nothing here can change or delete an entry (the database
 * refuses that too). Entries never contain passwords or other secrets; they are written by the services that do the work.
 */
public class AuditService {

    public static final int MAX_EXPORT_ROWS = 50_000;
    private static final int EXPORT_BATCH = 500;
    private static final int DESCRIBE_MAX = 200;

    /** Groups of related actions, matched by the start of the action code. OTHER is for display only. */
    public enum AuditCategory {
        SIGN_IN("Sign-in and accounts", "LOGIN_", "ACCOUNT_", "PASSWORD_", "INITIAL_ADMIN"),
        USERS("Users and roles", "USER_", "ROLE_"),
        STUDENTS("Students", "STUDENT_"),
        BOOKS("Books and copies", "BOOK_", "COPY_", "CATEGORY_"),
        CIRCULATION("Borrowing and returns", "LOAN_", "TRANSACTION"),
        SETTINGS("Settings", "SETTING_"),
        SYSTEM("Backup, reports and system", "BACKUP_", "RESTORE_", "REPORT_", "NOTIFICATION_", "AUDIT_"),
        OTHER("Other");

        private final String label;
        private final List<String> prefixes;

        AuditCategory(String label, String... prefixes) {
            this.label = label;
            this.prefixes = List.of(prefixes);
        }

        public String label() { return label; }

        /** The category an action code belongs to. */
        public static AuditCategory of(String action) {
            if (action != null) {
                for (AuditCategory c : values()) {
                    for (String p : c.prefixes) if (action.startsWith(p)) return c;
                }
            }
            return OTHER;
        }
    }

    public enum AuditSort {
        NEWEST(AuditRepository.ORDER_NEWEST),
        OLDEST(AuditRepository.ORDER_OLDEST),
        USER(AuditRepository.ORDER_USER),
        ACTION(AuditRepository.ORDER_ACTION);

        private final String orderBy;
        AuditSort(String orderBy) { this.orderBy = orderBy; }
    }

    /**
     * Every field except {@code sort} is optional. {@code search} looks at the action, the record, the details, the old
     * and new values and the user. The dates are inclusive and are days in the computer's time zone.
     */
    public record AuditFilter(String search, String user, AuditCategory category, LocalDate from, LocalDate to,
                              AuditSort sort) {
        public static AuditFilter none() {
            return new AuditFilter(null, null, null, null, null, AuditSort.NEWEST);
        }
    }

    /** One log entry as shown to people. {@code userName} is "Not signed in" when no user was involved. */
    public record AuditEntry(long id, String timeUtc, String userName, String username, String actionCode, String action,
                             String category, String entityType, String entityId, String details, String oldValue,
                             String newValue) {}

    private final DatabaseManager db;
    private final AuditRepository audit;
    private final ZoneId zone;

    public AuditService(DatabaseManager db, AuditRepository audit, ZoneId zone) {
        this.db = db;
        this.audit = audit;
        this.zone = zone;
    }

    public PageResult<AuditEntry> list(Session session, AuditFilter filter, int offset, int limit) {
        session.require(Permission.AUDIT_VIEW);
        Query query = toQuery(filter);
        return db.inTransactionless(c -> {
            List<AuditEntry> items = new ArrayList<>();
            for (AuditRow row : audit.find(c, query, Math.max(0, offset), Math.max(1, limit))) items.add(toEntry(row));
            return new PageResult<>(items, audit.count(c, query));
        });
    }

    /**
     * Writes every entry that matches the filter to a UTF-8 CSV file that Excel opens correctly (formula-like cells are
     * neutralised, times are the stored UTC times). The export itself is recorded in the audit log.
     *
     * @return number of entries written
     */
    public int exportCsv(Session session, AuditFilter filter, Path file) {
        session.require(Permission.AUDIT_VIEW);
        Query query = toQuery(filter);
        int total = db.inTransactionless(c -> audit.count(c, query));
        if (total == 0) throw new BusinessRuleException("There are no audit entries to export.");
        if (total > MAX_EXPORT_ROWS) {
            throw new BusinessRuleException("There are " + total + " matching entries. Narrow the filters to "
                    + MAX_EXPORT_ROWS + " or fewer and try again.");
        }
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write('﻿'); // byte order mark so Excel reads UTF-8 names correctly
            out.write(Csv.row(List.of("ID", "Time (UTC)", "User", "Username", "Action", "Action code", "Category",
                    "Record type", "Record ID", "Details", "Old value", "New value")));
            int written = 0;
            while (written < total) {
                int offset = written;
                List<AuditRow> batch = db.inTransactionless(c -> audit.find(c, query, offset, EXPORT_BATCH));
                if (batch.isEmpty()) break;
                for (AuditRow row : batch) {
                    AuditEntry e = toEntry(row);
                    out.write(Csv.row(List.of(String.valueOf(e.id()), e.timeUtc(), e.userName(), nz(e.username()),
                            e.action(), e.actionCode(), e.category(), nz(e.entityType()), nz(e.entityId()),
                            nz(e.details()), nz(e.oldValue()), nz(e.newValue()))));
                }
                written += batch.size();
            }
            out.flush();
            int count = written;
            db.inTransaction(c -> {
                audit.append(c, session.userId(), "AUDIT_EXPORTED", "audit_log", null,
                        "format=csv; records=" + count + "; filter=" + describe(filter));
                return null;
            });
            return count;
        } catch (IOException e) {
            try { Files.deleteIfExists(file); } catch (IOException ignored) { /* best effort */ }
            throw new BusinessRuleException("The file could not be written. Check that the location is writable and "
                    + "that the file is not open in another program.");
        }
    }

    // ------------------------------------------------------------------ internals

    private Query toQuery(AuditFilter filter) {
        AuditFilter f = filter == null ? AuditFilter.none() : filter;
        if (f.from() != null && f.to() != null && f.from().isAfter(f.to())) {
            throw new ValidationException("The \"from\" date cannot be after the \"to\" date.");
        }
        String search = blankToNull(f.search());
        List<String> prefixes = f.category() == null || f.category() == AuditCategory.OTHER
                ? List.of() : f.category().prefixes;
        String fromUtc = f.from() == null ? null : f.from().atStartOfDay(zone).toInstant().toString();
        String toUtc = f.to() == null ? null : f.to().plusDays(1).atStartOfDay(zone).toInstant().toString();
        AuditSort sort = f.sort() == null ? AuditSort.NEWEST : f.sort();
        return new Query(search, blankToNull(f.user()),
                search == null ? List.of() : AuditActionLabels.codesMatching(search),
                prefixes, fromUtc, toUtc, sort.orderBy);
    }

    private static AuditEntry toEntry(AuditRow r) {
        String user = r.userName() == null || r.userName().isBlank() ? "Not signed in" : r.userName();
        return new AuditEntry(r.id(), r.createdAt(), user, r.username(), r.action(),
                AuditActionLabels.label(r.action()), AuditCategory.of(r.action()).label(), readable(r.entityType()),
                r.entityId(), r.details(), r.oldValue(), r.newValue());
    }

    /** "transaction_item" becomes "Transaction item"; blank stays null. */
    private static String readable(String type) {
        if (type == null || type.isBlank()) return null;
        String t = type.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    private static String describe(AuditFilter f) {
        List<String> parts = new ArrayList<>();
        if (!isBlank(f.search())) parts.add("search=" + f.search().trim());
        if (!isBlank(f.user())) parts.add("user=" + f.user().trim());
        if (f.category() != null) parts.add("category=" + f.category().label());
        if (f.from() != null) parts.add("from=" + f.from());
        if (f.to() != null) parts.add("to=" + f.to());
        String text = parts.isEmpty() ? "none" : String.join(", ", parts);
        return text.length() > DESCRIBE_MAX ? text.substring(0, DESCRIBE_MAX - 3) + "..." : text;
    }

    private static String blankToNull(String s) { return isBlank(s) ? null : s.trim(); }
    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
    private static String nz(String s) { return s == null ? "" : s; }
}
