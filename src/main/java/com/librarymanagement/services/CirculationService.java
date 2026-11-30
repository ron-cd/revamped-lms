package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.CirculationRepository.CopyForIssue;
import com.librarymanagement.database.repositories.CirculationRepository.LoanItemRecord;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.StudentRepository.StudentRecord;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.validation.BookRules;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.StudentRules;
import com.librarymanagement.validation.ValidationException;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Circulation: lending books to students and taking them back. Every rule lives here (and in the database), never in the screen.
 * Borrowing rules come from the settings table: loan.max_active, loan.default_days, loan.block_when_overdue
 * and loan.max_days (the longest allowed loan, 60 days unless a setting says otherwise). There are no fines.
 */
public class CirculationService {

    public static final int DEFAULT_MAX_ACTIVE = 3;
    public static final int DEFAULT_LOAN_DAYS = 14;
    public static final int DEFAULT_MAX_LOAN_DAYS = 60;
    public static final int MAX_COPIES_PER_ISSUE = 20;

    /** The current borrowing rules, with today's date so the screen can offer a default due date. */
    public record LoanPolicy(int maxActive, int defaultDays, int maxDays, boolean blockWhenOverdue,
                             boolean renewalsEnabled, int maxRenewals, LocalDate today) {
        public LocalDate defaultDueDate() { return today.plusDays(defaultDays); }
        public LocalDate latestDueDate() { return today.plusDays(maxDays); }
    }

    /** Whether a student may borrow right now, with plain-language reasons when not. */
    public record Eligibility(long studentId, String studentNo, String name, String program, String grade,
                              String section, boolean active, int currentLoans, int overdueLoans, int maxLoans,
                              int remaining, List<String> blockers) {
        public boolean canBorrow() { return blockers.isEmpty(); }
    }

    public record IssueRequest(long studentId, List<Long> copyIds, LocalDate dueDate) {}

    public record IssuedItem(String bookTitle, String copyCode, String dueDate) {}

    public record IssueReceipt(long transactionId, String studentNo, String studentName, String issueDate,
                               List<IssuedItem> items) {}

    public enum ReturnCondition { GOOD, MINOR_DAMAGE, DAMAGED, LOST }

    /** A loan that has not been returned yet. daysOverdue is 0 unless the due date has passed. There are no fines. */
    public record ActiveLoan(long itemId, String copyCode, String bookTitle, String studentNo, String studentName,
                             String issueDate, String dueDate, boolean overdue, int daysOverdue,
                             int renewals, String renewalBlocker) {
        /** True when the loan can be renewed right now; otherwise {@code renewalBlocker} says why not. */
        public boolean canRenew() { return renewalBlocker == null; }
    }

    /** The result of extending a loan's due date. */
    public record RenewalReceipt(long itemId, String bookTitle, String copyCode, String studentNo, String studentName,
                                 String oldDueDate, String newDueDate, int renewalsUsed, int renewalsAllowed) {}

    /** @param returnDate null means today; it can be earlier (back to the issue date) but never in the future */
    public record ReturnRequest(long itemId, ReturnCondition condition, LocalDate returnDate, String notes) {}

    /** copyStatus is what the physical copy became: AVAILABLE, DAMAGED, MAINTENANCE or LOST. */
    public record ReturnReceipt(long returnId, String bookTitle, String copyCode, String studentNo, String studentName,
                                String returnDate, ReturnCondition condition, String copyStatus, int daysLate) {}

    private final DatabaseManager db;
    private final CirculationRepository circulation;
    private final StudentRepository students;
    private final SettingsRepository settings;
    private final AuditRepository audit;
    private final Clock clock;

    public CirculationService(DatabaseManager db, CirculationRepository circulation, StudentRepository students,
                              SettingsRepository settings, AuditRepository audit, Clock clock) {
        this.db = db;
        this.circulation = circulation;
        this.students = students;
        this.settings = settings;
        this.audit = audit;
        this.clock = clock;
    }

    public LoanPolicy policy(Session session) {
        session.require(Permission.CIRCULATION_ISSUE);
        return db.inTransactionless(this::loadPolicy);
    }

    public Eligibility eligibility(Session session, long studentId) {
        session.require(Permission.CIRCULATION_ISSUE);
        return db.inTransactionless(c -> eligibility(c, loadPolicy(c), studentId));
    }

    /**
     * Lends the chosen copies to the student in one transaction: either everything is recorded or nothing is.
     * Checks, in order: student exists and is active, within the borrowing limit, not blocked by overdue books,
     * due date allowed, and every copy exists, is available and belongs to a book that is not archived.
     */
    public IssueReceipt issue(Session session, IssueRequest request) {
        session.require(Permission.CIRCULATION_ISSUE);
        if (request == null || request.copyIds() == null || request.copyIds().isEmpty()) {
            throw new ValidationException("Select at least one book copy to issue.");
        }
        if (request.copyIds().size() > MAX_COPIES_PER_ISSUE) {
            throw new ValidationException("At most " + MAX_COPIES_PER_ISSUE + " copies can be issued at once.");
        }
        if (new HashSet<>(request.copyIds()).size() != request.copyIds().size()) {
            throw new ValidationException("The same copy was selected more than once.");
        }
        if (request.dueDate() == null) throw new ValidationException("Choose a due date.");

        return db.inTransaction(c -> {
            LoanPolicy policy = loadPolicy(c);
            LocalDate today = policy.today();
            if (!request.dueDate().isAfter(today)) {
                throw new ValidationException("The due date must be after today.");
            }
            if (request.dueDate().isAfter(policy.latestDueDate())) {
                throw new ValidationException("A loan can be at most " + policy.maxDays() + " days long.");
            }

            Eligibility eligibility = eligibility(c, policy, request.studentId());
            if (!eligibility.canBorrow()) throw new BusinessRuleException(eligibility.blockers().get(0));
            if (request.copyIds().size() > eligibility.remaining()) {
                throw new BusinessRuleException(eligibility.remaining() == 1
                        ? "This student can borrow only 1 more book (limit " + policy.maxActive() + ")."
                        : "This student can borrow only " + eligibility.remaining() + " more books (limit "
                                + policy.maxActive() + ").");
            }

            List<CopyForIssue> copies = new ArrayList<>();
            for (long copyId : request.copyIds()) {
                CopyForIssue copy = circulation.findCopyForIssue(c, copyId)
                        .orElseThrow(() -> new ValidationException("A selected copy no longer exists."));
                if (copy.archived()) {
                    throw new BusinessRuleException("\"" + copy.title() + "\" is archived and cannot be issued.");
                }
                if (!"AVAILABLE".equals(copy.status())) {
                    throw new BusinessRuleException("Copy " + copy.code() + " (" + copy.title()
                            + ") is not available. Its status is " + statusWord(copy.status()) + ".");
                }
                copies.add(copy);
            }

            String issueDate = today.toString();
            String dueDate = request.dueDate().toString();
            long transactionId = circulation.insertTransaction(c, request.studentId(), session.userId(), issueDate);
            List<IssuedItem> items = new ArrayList<>();
            List<String> codes = new ArrayList<>();
            for (CopyForIssue copy : copies) {
                circulation.insertItem(c, transactionId, copy.id(), dueDate);
                circulation.markCopyBorrowed(c, copy.id());
                items.add(new IssuedItem(copy.title(), copy.code(), dueDate));
                codes.add(copy.code());
            }
            audit.append(c, session.userId(), "LOAN_ISSUED", "transaction", String.valueOf(transactionId),
                    "student=" + eligibility.studentNo() + "; copies=" + String.join(", ", codes) + "; due=" + dueDate);
            return new IssueReceipt(transactionId, eligibility.studentNo(), eligibility.name(), issueDate, items);
        });
    }

    // ------------------------------------------------------------------ returning

    /** Loans not yet returned, most overdue first. Search matches student ID or name, book title, ISBN or copy code. */
    public PageResult<ActiveLoan> activeLoans(Session session, String search, boolean overdueOnly, int offset, int limit) {
        session.require(Permission.CIRCULATION_RETURN);
        return db.inTransactionless(c -> {
            LoanPolicy policy = loadPolicy(c);
            LocalDate today = policy.today();
            int safeOffset = Math.max(0, offset);
            int safeLimit = Math.max(1, limit);
            List<ActiveLoan> items = new ArrayList<>();
            for (LoanItemRecord r : circulation.activeLoans(c, search, overdueOnly, today.toString(), safeOffset, safeLimit)) {
                items.add(activeLoan(r, policy));
            }
            return new PageResult<>(items, circulation.countActiveLoans(c, search, overdueOnly, today.toString()));
        });
    }

    /**
     * Records the return of one loan item in one transaction: the return, the closed loan and the copy's new status
     * together, or nothing. The copy only becomes available again for Good and Minor damage. Damaged goes to
     * Damaged (or Under maintenance when {@code return.damaged_to_maintenance} is on) and Lost stays Lost.
     * A return can only be recorded once.
     */
    public ReturnReceipt returnLoan(Session session, ReturnRequest request) {
        session.require(Permission.CIRCULATION_RETURN);
        if (request == null || request.condition() == null) {
            throw new ValidationException("Choose the condition of the book.");
        }
        String notes = BookRules.normalize(request.notes());
        List<String> problems = BookRules.checkNotes(notes);
        if (!problems.isEmpty()) throw new ValidationException(problems);
        ReturnCondition condition = request.condition();
        if (condition != ReturnCondition.GOOD && notes.length() < 3) {
            throw new ValidationException(condition == ReturnCondition.LOST
                    ? "Add a short note about the lost book (for example, where or when it was lost)."
                    : "Add a short note describing the damage.");
        }

        return db.inTransaction(c -> {
            LocalDate today = today();
            LoanItemRecord item = circulation.findLoanItem(c, request.itemId())
                    .orElseThrow(() -> new ValidationException("That loan no longer exists."));
            if ("REVERSED".equals(item.itemStatus())) {
                throw new BusinessRuleException("This loan was reversed and cannot be returned.");
            }
            if (!"ACTIVE".equals(item.itemStatus())) {
                throw new BusinessRuleException("This book has already been returned.");
            }
            LocalDate issued = LocalDate.parse(item.issueDate());
            LocalDate due = LocalDate.parse(item.dueDate());
            LocalDate returnDate = request.returnDate() == null ? today : request.returnDate();
            if (returnDate.isAfter(today)) throw new ValidationException("The return date cannot be in the future.");
            if (returnDate.isBefore(issued)) {
                throw new ValidationException("The return date cannot be before the issue date (" + issued + ").");
            }

            String copyStatus = switch (condition) {
                case GOOD, MINOR_DAMAGE -> "AVAILABLE";
                case DAMAGED -> "true".equalsIgnoreCase(settings.get(c, "return.damaged_to_maintenance", "false").trim())
                        ? "MAINTENANCE" : "DAMAGED";
                case LOST -> "LOST";
            };
            // Order matters: the return first (needs an active loan), then the loan item, then the copy.
            long returnId = circulation.insertReturn(c, item.itemId(), returnDate.toString(), condition.name(),
                    session.userId(), notes);
            circulation.setItemStatus(c, item.itemId(), condition == ReturnCondition.LOST ? "LOST" : "RETURNED");
            circulation.setCopyStatus(c, item.copyId(), copyStatus);

            int daysLate = (int) Math.max(0, ChronoUnit.DAYS.between(due, returnDate));
            String name = StudentRules.displayName(item.lastName(), item.firstName(), item.middleName());
            audit.append(c, session.userId(), condition == ReturnCondition.LOST ? "LOAN_MARKED_LOST" : "LOAN_RETURNED",
                    "transaction_item", String.valueOf(item.itemId()),
                    "student=" + item.studentNo() + "; copy=" + item.copyCode() + "; condition=" + condition
                            + "; copy_status=" + copyStatus + "; days_late=" + daysLate);
            return new ReturnReceipt(returnId, item.bookTitle(), item.copyCode(), item.studentNo(), name,
                    returnDate.toString(), condition, copyStatus, daysLate);
        });
    }

    private static ActiveLoan activeLoan(LoanItemRecord r, LoanPolicy policy) {
        LocalDate due = LocalDate.parse(r.dueDate());
        int daysOverdue = (int) Math.max(0, ChronoUnit.DAYS.between(due, policy.today()));
        return new ActiveLoan(r.itemId(), r.copyCode(), r.bookTitle(), r.studentNo(),
                StudentRules.displayName(r.lastName(), r.firstName(), r.middleName()), r.issueDate(), r.dueDate(),
                daysOverdue > 0, daysOverdue, r.renewalCount(), renewalBlocker(r, policy));
    }

    // ------------------------------------------------------------------ renewing

    /**
     * Extends an open loan by the default borrowing period, counted from its current due date and never beyond the
     * longest allowed loan (loan.max_days after the issue date). Only when renewals are switched on, the student is
     * active, the loan is not overdue (return it first) and the renewal limit (loan.max_renewals) is not used up.
     */
    public RenewalReceipt renew(Session session, long itemId) {
        session.require(Permission.CIRCULATION_RETURN);
        return db.inTransaction(c -> {
            LoanPolicy policy = loadPolicy(c);
            LoanItemRecord item = circulation.findLoanItem(c, itemId)
                    .orElseThrow(() -> new ValidationException("That loan no longer exists."));
            String blocker = renewalBlocker(item, policy);
            if (blocker != null) throw new BusinessRuleException(blocker);

            LocalDate due = LocalDate.parse(item.dueDate());
            LocalDate longest = LocalDate.parse(item.issueDate()).plusDays(policy.maxDays());
            LocalDate newDue = due.plusDays(policy.defaultDays());
            if (newDue.isAfter(longest)) newDue = longest;
            if (!newDue.isAfter(due)) {
                throw new BusinessRuleException("This loan is already at the longest allowed period ("
                        + policy.maxDays() + " days from the issue date).");
            }
            if (!circulation.renewLoan(c, item.itemId(), newDue.toString())) {
                throw new BusinessRuleException("This loan is no longer open.");
            }
            int used = item.renewalCount() + 1;
            audit.append(c, session.userId(), "LOAN_RENEWED", "transaction_item", String.valueOf(item.itemId()),
                    "student=" + item.studentNo() + "; copy=" + item.copyCode() + "; renewal=" + used + " of "
                            + policy.maxRenewals(), item.dueDate(), newDue.toString());
            return new RenewalReceipt(item.itemId(), item.bookTitle(), item.copyCode(), item.studentNo(),
                    StudentRules.displayName(item.lastName(), item.firstName(), item.middleName()),
                    item.dueDate(), newDue.toString(), used, policy.maxRenewals());
        });
    }

    /** null when the loan may be renewed, otherwise the reason it may not. */
    private static String renewalBlocker(LoanItemRecord item, LoanPolicy policy) {
        if ("REVERSED".equals(item.itemStatus())) return "This loan was reversed and cannot be renewed.";
        if (!"ACTIVE".equals(item.itemStatus())) return "This book has already been returned.";
        if (!policy.renewalsEnabled()) return "Renewals are turned off in System Settings.";
        if (!item.studentActive()) return "This student is inactive, so the loan cannot be renewed.";
        if (LocalDate.parse(item.dueDate()).isBefore(policy.today())) {
            return "This loan is overdue. Return the book instead of renewing it.";
        }
        if (item.renewalCount() >= policy.maxRenewals()) {
            return "The renewal limit is reached (" + policy.maxRenewals()
                    + (policy.maxRenewals() == 1 ? " renewal" : " renewals") + " allowed).";
        }
        return null;
    }

    // ------------------------------------------------------------------ internals

    private LoanPolicy loadPolicy(Connection c) throws SQLException {
        int maxActive = Math.max(1, settings.getInt(c, "loan.max_active", DEFAULT_MAX_ACTIVE));
        int defaultDays = Math.max(1, settings.getInt(c, "loan.default_days", DEFAULT_LOAN_DAYS));
        int maxDays = Math.max(defaultDays, settings.getInt(c, "loan.max_days", DEFAULT_MAX_LOAN_DAYS));
        boolean block = "true".equalsIgnoreCase(settings.get(c, "loan.block_when_overdue", "true").trim());
        boolean renewals = "true".equalsIgnoreCase(settings.get(c, "loan.renewals_enabled", "false").trim());
        int maxRenewals = Math.max(1, settings.getInt(c, "loan.max_renewals", 1));
        return new LoanPolicy(maxActive, defaultDays, maxDays, block, renewals, maxRenewals, today());
    }

    private Eligibility eligibility(Connection c, LoanPolicy policy, long studentId) throws SQLException {
        StudentRecord s = students.findById(c, studentId)
                .orElseThrow(() -> new ValidationException("That student no longer exists."));
        int current = students.countActiveLoans(c, studentId);
        int overdue = students.countOverdueLoans(c, studentId, policy.today().toString());
        int remaining = Math.max(0, policy.maxActive() - current);

        List<String> blockers = new ArrayList<>();
        if (!s.active()) blockers.add("This student is inactive and cannot borrow books.");
        if (policy.blockWhenOverdue() && overdue > 0) {
            blockers.add(overdue == 1
                    ? "This student has 1 overdue book. It must be returned before borrowing more."
                    : "This student has " + overdue + " overdue books. They must be returned before borrowing more.");
        }
        if (remaining == 0) {
            blockers.add("Borrowing limit reached: " + current + " of " + policy.maxActive() + " books already borrowed.");
        }
        return new Eligibility(s.id(), s.studentNo(), StudentRules.displayName(s.lastName(), s.firstName(), s.middleName()),
                s.program(), s.grade(), s.section(), s.active(), current, overdue, policy.maxActive(), remaining,
                List.copyOf(blockers));
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
    }

    private static String statusWord(String status) {
        return switch (status) {
            case "BORROWED" -> "Borrowed";
            case "DAMAGED" -> "Damaged";
            case "LOST" -> "Lost";
            case "MAINTENANCE" -> "In maintenance";
            default -> status;
        };
    }
}
