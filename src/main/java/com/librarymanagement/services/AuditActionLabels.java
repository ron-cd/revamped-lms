package com.librarymanagement.services;

import java.util.Locale;
import java.util.Map;

/** Plain-language names for audit log action codes (shared by the dashboard and the audit log screen). */
public final class AuditActionLabels {

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("INITIAL_ADMIN_CREATED", "Created the administrator account"),
            Map.entry("LOGIN_SUCCESS", "Signed in"),
            Map.entry("LOGIN_FAILED", "Failed sign-in"),
            Map.entry("ACCOUNT_LOCKED", "Account locked"),
            Map.entry("USER_CREATED", "Created a user"),
            Map.entry("USER_UPDATED", "Updated a user"),
            Map.entry("USER_ACTIVATED", "Activated a user"),
            Map.entry("USER_DEACTIVATED", "Deactivated a user"),
            Map.entry("USER_UNLOCKED", "Unlocked a user"),
            Map.entry("ROLE_CHANGED", "Changed a user's role"),
            Map.entry("PASSWORD_CHANGED", "Changed a password"),
            Map.entry("PASSWORD_RESET", "Reset a password"),
            Map.entry("STUDENT_CREATED", "Added a student"),
            Map.entry("STUDENT_UPDATED", "Updated a student"),
            Map.entry("STUDENT_ACTIVATED", "Activated a student"),
            Map.entry("STUDENT_DEACTIVATED", "Deactivated a student"),
            Map.entry("BOOK_CREATED", "Added a book"),
            Map.entry("BOOK_UPDATED", "Updated a book"),
            Map.entry("BOOK_ARCHIVED", "Archived a book"),
            Map.entry("BOOK_RESTORED", "Restored a book"),
            Map.entry("COPY_ADDED", "Added book copies"),
            Map.entry("COPY_UPDATED", "Updated a copy"),
            Map.entry("COPY_STATUS_CHANGED", "Changed a copy's status"),
            Map.entry("COPY_REMOVED", "Removed a copy"),
            Map.entry("CATEGORY_CREATED", "Added a category"),
            Map.entry("CATEGORY_RENAMED", "Renamed a category"),
            Map.entry("CATEGORY_DELETED", "Deleted a category"),
            Map.entry("LOAN_ISSUED", "Issued books"),
            Map.entry("LOAN_RETURNED", "Returned a book"),
            Map.entry("LOAN_MARKED_LOST", "Marked a book lost"),
            Map.entry("LOAN_RENEWED", "Renewed a loan"),
            Map.entry("SETTING_CHANGED", "Changed a setting"),
            Map.entry("TRANSACTION_REVERSED", "Reversed a loan"),
            Map.entry("TRANSACTIONS_EXPORTED", "Exported transaction history"),
            Map.entry("AUDIT_EXPORTED", "Exported the audit log"),
            Map.entry("BACKUP_COMPLETED", "Backup completed"),
            Map.entry("BACKUP_FAILED", "Backup failed"),
            Map.entry("RESTORE_COMPLETED", "Restored a backup"),
            Map.entry("RESTORE_FAILED", "Restore failed"),
            Map.entry("REPORT_GENERATED", "Generated a report"),
            Map.entry("REPORT_EXPORTED", "Exported a report"));

    private AuditActionLabels() {}

    /** Action codes whose readable name contains the text (so a search for "renewed" finds LOAN_RENEWED). */
    public static java.util.List<String> codesMatching(String text) {
        if (text == null || text.isBlank()) return java.util.List.of();
        String needle = text.trim().toLowerCase(Locale.ROOT);
        return LABELS.entrySet().stream()
                .filter(e -> e.getValue().toLowerCase(Locale.ROOT).contains(needle))
                .map(Map.Entry::getKey).sorted().toList();
    }

    /** Known codes get a readable sentence; unknown ones are made readable ("SOME_ACTION" becomes "Some action"). */
    public static String label(String action) {
        if (action == null || action.isBlank()) return "Activity";
        String known = LABELS.get(action);
        if (known != null) return known;
        String text = action.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
