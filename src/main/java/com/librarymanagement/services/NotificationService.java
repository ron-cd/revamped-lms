package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.AuditRepository.AuditRow;
import com.librarymanagement.database.repositories.NotificationRepository;
import com.librarymanagement.database.repositories.NotificationRepository.ItemSummary;
import com.librarymanagement.database.repositories.NotificationRepository.LoanRef;
import com.librarymanagement.database.repositories.NotificationRepository.Row;
import com.librarymanagement.database.repositories.NotificationRepository.TransactionSummary;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.validation.StudentRules;
import com.librarymanagement.validation.ValidationException;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The notification centre. Nothing here needs the internet. Notifications come from two places:
 * <ul>
 *   <li><b>Scheduled local checks</b> (run by {@link #refresh}): one summary for books that are overdue and one for
 *       books due soon. Each is a single notification that is updated in place and raised again (unread) only when the
 *       set of loans it describes changes, so staff are not nagged with the same message every day.</li>
 *   <li><b>Real application events</b>, read from the audit log: books issued or returned, account locks, role
 *       changes, reversed loans, backups and system warnings. Events from before the first check, or older than three
 *       days, are not turned into notifications.</li>
 * </ul>
 * Notifications are shared by everyone who may see their type (the read state is shared, too). Which types a person
 * sees depends on their permissions. What is generated follows the notification preferences in System Settings.
 */
public class NotificationService {

    private static final String WATERMARK_KEY = "notifications.audit_watermark";
    private static final Duration EVENT_MAX_AGE = Duration.ofDays(3);
    private static final int MAX_EVENTS_PER_REFRESH = 200;
    private static final int MESSAGE_MAX = 240;
    private static final String DIGEST_OVERDUE = "digest:overdue";
    private static final String DIGEST_DUE_SOON = "digest:due_soon";

    public enum Level { INFO, SUCCESS, WARNING, DANGER }

    /** Where a notification leads. The screen decides how to open it (and checks the user may). */
    public enum Destination { NONE, RETURN_BOOK, TRANSACTION_HISTORY, AUDIT_LOGS }

    /** {@code audience}: the permission needed to see this type (on top of viewing notifications at all). */
    public enum NotificationType {
        DUE_SOON("Due soon", Level.WARNING, Permission.NOTIFICATION_VIEW, Destination.RETURN_BOOK),
        OVERDUE("Overdue", Level.DANGER, Permission.NOTIFICATION_VIEW, Destination.RETURN_BOOK),
        LOAN_ISSUED("Books issued", Level.SUCCESS, Permission.NOTIFICATION_VIEW, Destination.TRANSACTION_HISTORY),
        LOAN_RETURNED("Book returned", Level.SUCCESS, Permission.NOTIFICATION_VIEW, Destination.TRANSACTION_HISTORY),
        BACKUP_COMPLETED("Backup completed", Level.SUCCESS, Permission.BACKUP_MANAGE, Destination.NONE),
        BACKUP_FAILED("Backup failed", Level.DANGER, Permission.BACKUP_MANAGE, Destination.NONE),
        SYSTEM_WARNING("System warning", Level.WARNING, Permission.SETTINGS_MANAGE, Destination.NONE),
        ADMIN_EVENT("Administration", Level.INFO, Permission.AUDIT_VIEW, Destination.AUDIT_LOGS);

        private final String label;
        private final Level level;
        private final Permission audience;
        private final Destination destination;

        NotificationType(String label, Level level, Permission audience, Destination destination) {
            this.label = label;
            this.level = level;
            this.audience = audience;
            this.destination = destination;
        }

        public String label() { return label; }
        public Level level() { return level; }
        public Permission audience() { return audience; }
        public Destination destination() { return destination; }
    }

    /** Groups for the filter on the notification screen. */
    public enum Group {
        DUE_DATES("Due dates and overdue", NotificationType.DUE_SOON, NotificationType.OVERDUE),
        ACTIVITY("Borrowing and returns", NotificationType.LOAN_ISSUED, NotificationType.LOAN_RETURNED),
        BACKUPS("Backups", NotificationType.BACKUP_COMPLETED, NotificationType.BACKUP_FAILED),
        ADMINISTRATION("Administration and system", NotificationType.ADMIN_EVENT, NotificationType.SYSTEM_WARNING);

        private final String label;
        private final List<NotificationType> types;

        Group(String label, NotificationType... types) {
            this.label = label;
            this.types = List.of(types);
        }

        public String label() { return label; }
    }

    /** UNREAD and ALL leave out archived notifications. */
    public enum View { UNREAD, ALL, ARCHIVED }

    /** {@code group} null means every type the user may see. */
    public record NotificationFilter(View view, Group group) {
        public static NotificationFilter unread() { return new NotificationFilter(View.UNREAD, null); }
    }

    public record NotificationItem(long id, NotificationType type, String title, String message, String createdUtc,
                                   boolean read, boolean archived) {
        public Destination destination() { return type.destination(); }
    }

    private final DatabaseManager db;
    private final NotificationRepository notifications;
    private final AuditRepository audit;
    private final SettingsRepository settings;
    private final Clock clock;

    public NotificationService(DatabaseManager db, NotificationRepository notifications, AuditRepository audit,
                               SettingsRepository settings, Clock clock) {
        this.db = db;
        this.notifications = notifications;
        this.audit = audit;
        this.settings = settings;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ generating

    /**
     * Runs the scheduled checks and turns new application events into notifications. Safe to call as often as you
     * like: the same situation or event never produces a second notification.
     *
     * @return how many notifications were created or raised again
     */
    public synchronized int refresh(Session session) {
        session.require(Permission.NOTIFICATION_VIEW);
        return db.inTransaction(c -> {
            Settings prefs = SettingsService.read(settings, c);
            int changed = readEvents(c, prefs, session.userId());
            changed += checkDigests(c, prefs);
            return changed;
        });
    }

    private int readEvents(java.sql.Connection c, Settings prefs, long userId) throws SQLException {
        long max = audit.maxId(c);
        long mark = parse(settings.get(c, WATERMARK_KEY, ""));
        if (mark < 0) { // first check: start from now, so old history does not flood the centre
            settings.set(c, WATERMARK_KEY, String.valueOf(max), userId);
            return 0;
        }
        if (max <= mark) return 0;

        String since = clock.instant().minus(EVENT_MAX_AGE).truncatedTo(ChronoUnit.SECONDS).toString();
        int created = 0;
        for (AuditRow e : audit.eventsBetween(c, mark, max, EVENT_ACTIONS, since, MAX_EVENTS_PER_REFRESH)) {
            if (createFromEvent(c, prefs, e)) created++;
        }
        settings.set(c, WATERMARK_KEY, String.valueOf(max), userId);
        return created;
    }

    private static final List<String> EVENT_ACTIONS = List.of("LOAN_ISSUED", "LOAN_RETURNED", "ACCOUNT_LOCKED",
            "ROLE_CHANGED", "TRANSACTION_REVERSED", "BACKUP_COMPLETED", "BACKUP_FAILED", "RESTORE_COMPLETED", "RESTORE_FAILED",
            "SYSTEM_WARNING");

    private boolean createFromEvent(java.sql.Connection c, Settings prefs, AuditRow e) throws SQLException {
        String actor = e.userName() == null || e.userName().isBlank() ? "Someone" : e.userName();
        String key = "audit:" + e.id();
        switch (e.action()) {
            case "LOAN_ISSUED" -> {
                if (!prefs.notifyLoanEvents()) return false;
                Long id = number(e.entityId());
                Optional<TransactionSummary> t = id == null ? Optional.empty() : notifications.transactionSummary(c, id);
                if (t.isEmpty()) return false;
                TransactionSummary s = t.get();
                String books = s.items() == 1 ? "1 book" : s.items() + " books";
                return insert(c, NotificationType.LOAN_ISSUED, "Books issued",
                        books + " issued to " + name(s.lastName(), s.firstName(), s.middleName()) + " ("
                                + s.studentNo() + ") by " + actor + ".", "transaction", number(e.entityId()), key, e);
            }
            case "LOAN_RETURNED" -> {
                if (!prefs.notifyLoanEvents()) return false;
                Long id = number(e.entityId());
                Optional<ItemSummary> t = id == null ? Optional.empty() : notifications.itemSummary(c, id);
                if (t.isEmpty()) return false;
                ItemSummary s = t.get();
                return insert(c, NotificationType.LOAN_RETURNED, "Book returned",
                        "\"" + s.bookTitle() + "\" was returned by " + name(s.lastName(), s.firstName(), s.middleName())
                                + " (" + s.studentNo() + "), received by " + actor + ".", "transaction_item",
                        number(e.entityId()), key, e);
            }
            case "ACCOUNT_LOCKED" -> {
                if (!prefs.notifyAdminEvents()) return false;
                String who = e.username() == null ? "An account" : "The account \"" + e.username() + "\"";
                return insert(c, NotificationType.ADMIN_EVENT, "Account locked",
                        who + " was locked after repeated failed sign-ins.", "user", number(e.entityId()), key, e);
            }
            case "ROLE_CHANGED" -> {
                if (!prefs.notifyAdminEvents()) return false;
                return insert(c, NotificationType.ADMIN_EVENT, "Role changed",
                        actor + " changed the role of " + detail(e.details(), "username") + " from "
                                + nz(e.oldValue()) + " to " + nz(e.newValue()) + ".", "user", number(e.entityId()), key, e);
            }
            case "TRANSACTION_REVERSED" -> {
                if (!prefs.notifyAdminEvents()) return false;
                return insert(c, NotificationType.ADMIN_EVENT, "Loan reversed",
                        actor + " reversed a loan. " + nz(e.details()), "transaction_item", number(e.entityId()), key, e);
            }
            case "BACKUP_COMPLETED" -> {
                if (!prefs.notifyBackup()) return false;
                return insert(c, NotificationType.BACKUP_COMPLETED, "Backup completed", nz(e.details()), null, null, key, e);
            }
            case "BACKUP_FAILED" -> {
                if (!prefs.notifyBackup()) return false;
                return insert(c, NotificationType.BACKUP_FAILED, "Backup failed", nz(e.details()), null, null, key, e);
            }
            case "RESTORE_COMPLETED" -> {
                if (!prefs.notifyAdminEvents()) return false;
                return insert(c, NotificationType.ADMIN_EVENT, "Database restored", nz(e.details()), null, null, key, e);
            }
            case "RESTORE_FAILED" -> {
                if (!prefs.notifyBackup()) return false;
                return insert(c, NotificationType.BACKUP_FAILED, "Restore failed", nz(e.details()), null, null, key, e);
            }
            case "SYSTEM_WARNING" -> { // warnings are never switched off
                return insert(c, NotificationType.SYSTEM_WARNING, "System warning", nz(e.details()), null, null, key, e);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean insert(java.sql.Connection c, NotificationType type, String title, String message,
                           String relatedType, Long relatedId, String key, AuditRow e) throws SQLException {
        return notifications.insertIfAbsent(c, type.name(), title, shorten(message), relatedType, relatedId, key,
                e.createdAt());
    }

    /** One summary each for overdue and due-soon loans, kept in step with the loans that exist right now. */
    private int checkDigests(java.sql.Connection c, Settings prefs) throws SQLException {
        LocalDate today = today();
        String now = clock.instant().truncatedTo(ChronoUnit.SECONDS).toString();
        int changed = 0;

        List<LoanRef> overdue = prefs.notifyOverdue() ? notifications.openLoansDueBefore(c, today.toString()) : List.of();
        if (overdue.isEmpty()) {
            if (notifications.resolveDigest(c, DIGEST_OVERDUE)) changed++;
        } else {
            int students = (int) overdue.stream().map(LoanRef::studentId).distinct().count();
            String message = count(overdue.size(), "book") + (overdue.size() == 1 ? " is" : " are") + " overdue, borrowed by "
                    + count(students, "student") + ". Open Return Book to see them.";
            if (notifications.upsertDigest(c, NotificationType.OVERDUE.name(), DIGEST_OVERDUE, "Overdue books", message,
                    stateKey(0, overdue), now)) changed++;
        }

        List<LoanRef> soon = prefs.notifyDueSoon()
                ? notifications.openLoansDueBetween(c, today.toString(), today.plusDays(prefs.dueSoonDays()).toString())
                : List.of();
        if (soon.isEmpty()) {
            if (notifications.resolveDigest(c, DIGEST_DUE_SOON)) changed++;
        } else {
            int students = (int) soon.stream().map(LoanRef::studentId).distinct().count();
            String window = prefs.dueSoonDays() == 1 ? "today or tomorrow" : "within the next " + prefs.dueSoonDays() + " days";
            String message = count(soon.size(), "book") + (soon.size() == 1 ? " is" : " are") + " due " + window
                    + ", borrowed by " + count(students, "student") + ". Open Return Book to see them.";
            if (notifications.upsertDigest(c, NotificationType.DUE_SOON.name(), DIGEST_DUE_SOON, "Books due soon", message,
                    stateKey(prefs.dueSoonDays(), soon), now)) changed++;
        }
        return changed;
    }

    /** Identifies the situation a summary describes: the window plus exactly which loans are in it. */
    private static String stateKey(int window, List<LoanRef> loans) {
        List<Long> ids = loans.stream().map(LoanRef::itemId).sorted().toList();
        return window + ":" + ids.size() + ":" + Integer.toHexString(ids.hashCode());
    }

    // ------------------------------------------------------------------ reading and managing

    /** Notifications the user may see that are new (unread and not archived). Used for the bell. */
    public int unreadCount(Session session) {
        session.require(Permission.NOTIFICATION_VIEW);
        List<String> types = visibleTypes(session, null);
        return db.inTransactionless(c -> notifications.count(c, types, View.UNREAD.name()));
    }

    /** The filter groups that contain at least one type this user may see. */
    public List<Group> groupsFor(Session session) {
        return Arrays.stream(Group.values())
                .filter(g -> g.types.stream().anyMatch(t -> session.has(t.audience())))
                .collect(Collectors.toList());
    }

    public PageResult<NotificationItem> list(Session session, NotificationFilter filter, int offset, int limit) {
        session.require(Permission.NOTIFICATION_VIEW);
        NotificationFilter f = filter == null ? NotificationFilter.unread() : filter;
        View view = f.view() == null ? View.UNREAD : f.view();
        List<String> types = visibleTypes(session, f.group());
        return db.inTransactionless(c -> {
            List<NotificationItem> items = new ArrayList<>();
            for (Row r : notifications.find(c, types, view.name(), Math.max(0, offset), Math.max(1, limit))) {
                items.add(toItem(r));
            }
            return new PageResult<>(items, notifications.count(c, types, view.name()));
        });
    }

    public void setRead(Session session, long id, boolean read) {
        change(session, id, c -> notifications.setRead(c, id, read));
    }

    /** Archiving hides a notification from the normal lists (it also counts as read). */
    public void archive(Session session, long id) {
        change(session, id, c -> notifications.setArchived(c, id, true));
    }

    public void restore(Session session, long id) {
        change(session, id, c -> notifications.setArchived(c, id, false));
    }

    /** @return how many notifications were marked read */
    public int markAllRead(Session session) {
        session.require(Permission.NOTIFICATION_VIEW);
        List<String> types = visibleTypes(session, null);
        return db.inTransaction(c -> notifications.markAllRead(c, types));
    }

    /** Archives every notification that has been read. @return how many were archived */
    public int archiveRead(Session session) {
        session.require(Permission.NOTIFICATION_VIEW);
        List<String> types = visibleTypes(session, null);
        return db.inTransaction(c -> notifications.archiveRead(c, types));
    }

    // ------------------------------------------------------------------ internals

    private interface Change { boolean apply(java.sql.Connection c) throws SQLException; }

    private void change(Session session, long id, Change change) {
        session.require(Permission.NOTIFICATION_VIEW);
        List<String> allowed = visibleTypes(session, null);
        db.inTransaction(c -> {
            Row row = notifications.findById(c, id)
                    .orElseThrow(() -> new ValidationException("That notification is not available."));
            if (!allowed.contains(row.type())) throw new ValidationException("That notification is not available.");
            change.apply(c);
            return null;
        });
    }

    /** The types this user may see, narrowed to a group when one is given. */
    private static List<String> visibleTypes(Session session, Group group) {
        return Arrays.stream(NotificationType.values())
                .filter(t -> session.has(t.audience()))
                .filter(t -> group == null || group.types.contains(t))
                .map(Enum::name)
                .collect(Collectors.toList());
    }

    private static NotificationItem toItem(Row r) {
        NotificationType type;
        try {
            type = NotificationType.valueOf(r.type());
        } catch (IllegalArgumentException e) {
            type = NotificationType.SYSTEM_WARNING;
        }
        return new NotificationItem(r.id(), type, r.title(), r.message(), r.createdAt(), r.read(), r.archived());
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private static String name(String last, String first, String middle) {
        return StudentRules.displayName(last, first, middle);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Value of "key=value" inside a "a=b; c=d" details string (empty when absent). */
    private static String detail(String details, String key) {
        if (details == null) return "";
        for (String part : details.split(";")) {
            String p = part.trim();
            if (p.startsWith(key + "=")) return p.substring(key.length() + 1);
        }
        return "";
    }

    private static long parse(String text) {
        try {
            return text == null || text.isBlank() ? -1 : Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static Long number(String text) {
        try {
            return text == null ? null : Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String shorten(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return t.length() <= MESSAGE_MAX ? t : t.substring(0, MESSAGE_MAX - 3) + "...";
    }
}
