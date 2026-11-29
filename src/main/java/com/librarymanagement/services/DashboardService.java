package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.DashboardRepository;
import com.librarymanagement.database.repositories.DashboardRepository.ActivityRow;
import com.librarymanagement.database.repositories.DashboardRepository.Counts;
import com.librarymanagement.database.repositories.DashboardRepository.LoanRow;
import com.librarymanagement.database.repositories.DashboardRepository.OverdueTotals;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.validation.StudentRules;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything the dashboard shows, counted from the database each time it is opened. Which sections a user gets
 * follows their permissions: statistics for everyone who may open the dashboard; borrowing and return lists scoped
 * like Transaction History (everyone's, or only the user's own); overdue and due-soon loans for people who can take
 * returns; recent activity for auditors, or the user's own actions for everyone else. A section the user may not
 * see comes back as null. There are no fines anywhere.
 */
public class DashboardService {

    public static final int LIST_SIZE = 5;
    public static final int ACTIVITY_SIZE = 8;
    public static final int DUE_SOON_DAYS = 7;
    private static final int DETAILS_MAX = 90;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("MMM d, HH:mm");

    public record Stats(int totalBooks, int availableCopies, int students, int currentlyIssued, int overdue, int damaged) {}

    public record LoanLine(String studentNo, String studentName, String bookTitle, String copyCode, String date) {}

    public record ReturnLine(String studentNo, String studentName, String bookTitle, String copyCode, String date,
                             ReturnCondition condition) {}

    public record OverdueLine(String studentNo, String studentName, String bookTitle, String copyCode, String dueDate,
                              int daysOverdue) {}

    /** {@code loans} and {@code students} cover every overdue loan, not just the lines shown. */
    public record OverdueSummary(int loans, int students, int oldestDaysOverdue, List<OverdueLine> items) {}

    /** {@code daysLeft} is 0 for loans due today. */
    public record DueLine(String studentNo, String studentName, String bookTitle, String copyCode, String dueDate,
                          int daysLeft) {}

    public record DueSoon(int loans, int windowDays, List<DueLine> items) {}

    public record ActivityLine(String when, String user, String action, String details) {}

    /**
     * Null sections are not available to this user. {@code ownTransactionsOnly} and {@code ownActivityOnly} say the
     * lists show only what this user did.
     */
    public record DashboardData(Stats stats, List<LoanLine> recentIssues, List<ReturnLine> recentReturns,
                                boolean ownTransactionsOnly, OverdueSummary overdue, DueSoon dueSoon,
                                List<ActivityLine> activity, boolean ownActivityOnly) {}

    private final DatabaseManager db;
    private final DashboardRepository repository;
    private final Clock clock;

    public DashboardService(DatabaseManager db, DashboardRepository repository, Clock clock) {
        this.db = db;
        this.repository = repository;
        this.clock = clock;
    }

    public DashboardData load(Session session) {
        session.require(Permission.DASHBOARD_VIEW);
        boolean allTransactions = session.has(Permission.TRANSACTION_VIEW_ALL);
        boolean ownTransactions = !allTransactions && session.has(Permission.TRANSACTION_VIEW_OWN);
        boolean circulation = session.has(Permission.CIRCULATION_RETURN);
        boolean allActivity = session.has(Permission.AUDIT_VIEW);

        return db.inTransactionless(c -> {
            LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
            String todayIso = today.toString();

            Counts n = repository.counts(c, todayIso);
            Stats stats = new Stats(n.totalBooks(), n.availableCopies(), n.students(), n.issued(), n.overdue(), n.damaged());

            Long scope = allTransactions ? null : session.userId();
            List<LoanLine> issues = null;
            List<ReturnLine> returns = null;
            if (allTransactions || ownTransactions) {
                issues = new ArrayList<>();
                for (LoanRow r : repository.recentIssues(c, scope, LIST_SIZE)) {
                    issues.add(new LoanLine(r.studentNo(), name(r), r.bookTitle(), r.copyCode(), r.issueDate()));
                }
                returns = new ArrayList<>();
                for (LoanRow r : repository.recentReturns(c, scope, LIST_SIZE)) {
                    String[] parts = r.extra().split("\\|", 2); // "CONDITION|return date"
                    returns.add(new ReturnLine(r.studentNo(), name(r), r.bookTitle(), r.copyCode(), parts[1],
                            ReturnCondition.valueOf(parts[0])));
                }
            }

            OverdueSummary overdue = null;
            DueSoon dueSoon = null;
            if (circulation) {
                OverdueTotals totals = repository.overdueTotals(c, todayIso);
                List<OverdueLine> lines = new ArrayList<>();
                for (LoanRow r : repository.overdue(c, todayIso, LIST_SIZE)) {
                    lines.add(new OverdueLine(r.studentNo(), name(r), r.bookTitle(), r.copyCode(), r.dueDate(),
                            daysBetween(LocalDate.parse(r.dueDate()), today)));
                }
                int oldest = totals.oldestDue() == null ? 0 : daysBetween(LocalDate.parse(totals.oldestDue()), today);
                overdue = new OverdueSummary(totals.loans(), totals.students(), oldest, List.copyOf(lines));

                String last = today.plusDays(DUE_SOON_DAYS).toString();
                List<DueLine> due = new ArrayList<>();
                for (LoanRow r : repository.dueBetween(c, todayIso, last, LIST_SIZE)) {
                    due.add(new DueLine(r.studentNo(), name(r), r.bookTitle(), r.copyCode(), r.dueDate(),
                            daysBetween(today, LocalDate.parse(r.dueDate()))));
                }
                dueSoon = new DueSoon(repository.countDueBetween(c, todayIso, last), DUE_SOON_DAYS, List.copyOf(due));
            }

            List<ActivityLine> activity = new ArrayList<>();
            for (ActivityRow a : repository.recentActivity(c, allActivity ? null : session.userId(), ACTIVITY_SIZE)) {
                activity.add(new ActivityLine(stamp(a.createdAt()), a.userName(), AuditActionLabels.label(a.action()),
                        shorten(a.details())));
            }

            return new DashboardData(stats,
                    issues == null ? null : List.copyOf(issues), returns == null ? null : List.copyOf(returns),
                    ownTransactions, overdue, dueSoon, List.copyOf(activity), !allActivity);
        });
    }

    private static String name(LoanRow r) {
        return StudentRules.displayName(r.lastName(), r.firstName(), r.middleName());
    }

    private static int daysBetween(LocalDate from, LocalDate to) {
        return (int) Math.max(0, ChronoUnit.DAYS.between(from, to));
    }

    /** Stored times are UTC; people see local time. */
    private static String stamp(String utcIso) {
        try {
            return LocalDateTime.ofInstant(Instant.parse(utcIso), ZoneId.systemDefault()).format(STAMP);
        } catch (RuntimeException e) {
            return utcIso == null ? "" : utcIso;
        }
    }

    private static String shorten(String details) {
        if (details == null) return "";
        String t = details.trim().replaceAll("\\s+", " ");
        return t.length() <= DETAILS_MAX ? t : t.substring(0, DETAILS_MAX - 3) + "...";
    }
}
