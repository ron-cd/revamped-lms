package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.TransactionRepository;
import com.librarymanagement.database.repositories.TransactionRepository.CorrectionRow;
import com.librarymanagement.database.repositories.TransactionRepository.HistoryRow;
import com.librarymanagement.database.repositories.TransactionRepository.Query;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.utils.Csv;
import com.librarymanagement.validation.BookRules;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.StudentRules;
import com.librarymanagement.validation.ValidationException;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * Transaction history: who borrowed what, when it was due and how it ended. Read access is scoped by role
 * (Administrator and Librarian see everything, an Assistant sees only the loans they issued or took back).
 * History is never deleted. The one change allowed is an administrator's reversal of a loan recorded in error,
 * which needs a reason, keeps the original rows, and writes a correction record and an audit entry.
 */
public class TransactionService {

    public static final int MAX_EXPORT_ROWS = 50_000;
    public static final int MAX_REASON_LENGTH = 255;
    private static final int EXPORT_BATCH = 500;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** What the History screen can filter on. ACTIVE means on loan and not yet overdue. */
    public enum HistoryStatus { ACTIVE, OVERDUE, RETURNED, LOST, REVERSED }

    public enum HistorySort {
        NEWEST(TransactionRepository.ORDER_NEWEST),
        OLDEST(TransactionRepository.ORDER_OLDEST),
        DUE_EARLIEST(TransactionRepository.ORDER_DUE_EARLIEST),
        DUE_LATEST(TransactionRepository.ORDER_DUE_LATEST),
        STUDENT(TransactionRepository.ORDER_STUDENT),
        BOOK(TransactionRepository.ORDER_BOOK),
        RETURNED_LATEST(TransactionRepository.ORDER_RETURNED_LATEST);

        private final String orderBy;
        HistorySort(String orderBy) { this.orderBy = orderBy; }
    }

    /**
     * Every field except {@code sort} is optional (null or blank means no restriction). The dates are inclusive and
     * apply to the issue date. {@code search} looks at everything (transaction number, student, book, copy, staff).
     */
    public record HistoryFilter(String search, String student, String book, HistoryStatus status,
                                LocalDate from, LocalDate to, HistorySort sort) {
        public static HistoryFilter none() {
            return new HistoryFilter(null, null, null, null, null, null, HistorySort.NEWEST);
        }
    }

    /** The state of one loan as shown to people. */
    public enum LoanStatus { ACTIVE, OVERDUE, RETURNED, LOST, REVERSED }

    /**
     * One loan. {@code returnDate}, {@code condition} and {@code returnedBy} are null until it is returned.
     * {@code daysLate}: for an open loan, days past the due date so far; for a returned one, how late it came back.
     * {@code processedBy} is whoever last handled it (the person who took it back, or else who issued it).
     */
    public record HistoryEntry(long itemId, long transactionId, String transactionCode, String studentNo,
                               String studentName, String bookCode, String bookTitle, String copyCode,
                               String issueDate, String dueDate, String returnDate, LoanStatus status,
                               ReturnCondition condition, int daysLate, String issuedBy, String returnedBy,
                               String processedBy, String notes) {}

    public record Correction(String action, String reason, String performedBy, String performedAt) {}

    /** {@code canReverse}: the viewer may reverse this loan (administrator, and not already reversed). */
    public record HistoryDetails(HistoryEntry entry, String copyStatus, List<Correction> corrections,
                                 boolean canReverse) {}

    private final DatabaseManager db;
    private final TransactionRepository transactions;
    private final CirculationRepository circulation;
    private final AuditRepository audit;
    private final Clock clock;

    public TransactionService(DatabaseManager db, TransactionRepository transactions, CirculationRepository circulation,
                              AuditRepository audit, Clock clock) {
        this.db = db;
        this.transactions = transactions;
        this.circulation = circulation;
        this.audit = audit;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ viewing

    public PageResult<HistoryEntry> history(Session session, HistoryFilter filter, int offset, int limit) {
        requireView(session);
        Query query = toQuery(session, filter);
        return db.inTransactionless(c -> {
            LocalDate today = today();
            List<HistoryEntry> items = new ArrayList<>();
            for (HistoryRow row : transactions.find(c, query, Math.max(0, offset), Math.max(1, limit))) {
                items.add(toEntry(row, today));
            }
            return new PageResult<>(items, transactions.count(c, query));
        });
    }

    /** Full details of one loan item, including any corrections made to it. */
    public HistoryDetails details(Session session, long itemId) {
        requireView(session);
        return db.inTransactionless(c -> {
            HistoryRow row = transactions.findOne(c, itemId, scope(session))
                    .orElseThrow(() -> new ValidationException("That record is not available."));
            List<Correction> corrections = new ArrayList<>();
            for (CorrectionRow r : transactions.corrections(c, itemId)) {
                corrections.add(new Correction(actionLabel(r.action()), r.reason(), r.performedBy(), stamp(r.performedAt())));
            }
            boolean canReverse = session.has(Permission.TRANSACTION_CORRECT) && !"REVERSED".equals(row.itemStatus());
            return new HistoryDetails(toEntry(row, today()), row.copyStatus(), List.copyOf(corrections), canReverse);
        });
    }

    // ------------------------------------------------------------------ export

    /**
     * Writes every record that matches the filter (and that the user may see) to a UTF-8 CSV file that Excel opens
     * correctly. Cells that could run as spreadsheet formulas are neutralised. The export is recorded in the audit log.
     *
     * @return number of records written
     */
    public int exportCsv(Session session, HistoryFilter filter, Path file) {
        requireView(session);
        Query query = toQuery(session, filter);
        int total = db.inTransactionless(c -> transactions.count(c, query));
        if (total == 0) throw new BusinessRuleException("There are no records to export.");
        if (total > MAX_EXPORT_ROWS) {
            throw new BusinessRuleException("There are " + total + " matching records. Narrow the filters to "
                    + MAX_EXPORT_ROWS + " or fewer and try again.");
        }
        LocalDate today = today();
        try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write('﻿'); // byte order mark so Excel reads UTF-8 names correctly
            out.write(Csv.row(List.of("Transaction ID", "Student ID", "Student", "Book ID", "Book title", "Copy ID",
                    "Issue date", "Due date", "Return date", "Status", "Condition", "Days late", "Issued by",
                    "Returned by", "Notes")));
            int written = 0;
            while (written < total) {
                int offset = written;
                List<HistoryRow> batch = db.inTransactionless(c -> transactions.find(c, query, offset, EXPORT_BATCH));
                if (batch.isEmpty()) break;
                for (HistoryRow row : batch) {
                    HistoryEntry e = toEntry(row, today);
                    out.write(Csv.row(List.of(e.transactionCode(), e.studentNo(), e.studentName(), e.bookCode(),
                            e.bookTitle(), e.copyCode(), e.issueDate(), e.dueDate(), nz(e.returnDate()),
                            statusLabel(e.status()), e.condition() == null ? "" : conditionLabel(e.condition()),
                            String.valueOf(e.daysLate()), e.issuedBy(), nz(e.returnedBy()), nz(e.notes()))));
                }
                written += batch.size();
            }
            out.flush();
            int count = written;
            db.inTransaction(c -> {
                audit.append(c, session.userId(), "TRANSACTIONS_EXPORTED", "transaction", null,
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

    // ------------------------------------------------------------------ reversal

    /**
     * Reverses a loan that was recorded in error (an administrator only). Nothing is deleted: the loan item is marked
     * Reversed, a correction record keeps the before and after values and the reason, and the audit log notes it.
     * A loan that was still open frees its copy again. For a loan that was already returned or lost the copy is
     * left exactly as it is, because it physically came back (or was lost); fix the copy in Books if needed.
     * A loan can only be reversed once.
     */
    public void reverse(Session session, long itemId, String reason) {
        session.require(Permission.TRANSACTION_CORRECT);
        String text = BookRules.normalize(reason);
        if (text.length() < 3) throw new ValidationException("Give a reason for the reversal (at least 3 characters).");
        if (text.length() > MAX_REASON_LENGTH) {
            throw new ValidationException("The reason can be at most " + MAX_REASON_LENGTH + " characters.");
        }

        db.inTransaction(c -> {
            HistoryRow row = transactions.findOne(c, itemId, null)
                    .orElseThrow(() -> new ValidationException("That loan no longer exists."));
            if ("REVERSED".equals(row.itemStatus())) throw new BusinessRuleException("This loan has already been reversed.");

            boolean wasOpen = "ACTIVE".equals(row.itemStatus());
            // Order matters: close the loan item first, then the copy may leave BORROWED.
            circulation.setItemStatus(c, row.itemId(), "REVERSED");
            String copyAfter = row.copyStatus();
            if (wasOpen && "BORROWED".equals(row.copyStatus())) {
                circulation.setCopyStatus(c, row.copyId(), "AVAILABLE");
                copyAfter = "AVAILABLE";
            }

            String before = json("item_status", row.itemStatus(), "copy_status", row.copyStatus(),
                    "return_date", row.returnDate(), "return_condition", row.returnCondition());
            String after = json("item_status", "REVERSED", "copy_status", copyAfter,
                    "return_date", row.returnDate(), "return_condition", row.returnCondition());
            transactions.insertCorrection(c, row.itemId(), "REVERSE", text, session.userId(), before, after);
            audit.append(c, session.userId(), "TRANSACTION_REVERSED", "transaction_item", String.valueOf(row.itemId()),
                    "transaction=" + code(row.transactionId()) + "; student=" + row.studentNo() + "; copy="
                            + row.copyCode() + "; was=" + row.itemStatus() + "; copy_status=" + copyAfter
                            + "; reason=" + text,
                    row.itemStatus(), "REVERSED");
            return null;
        });
    }

    // ------------------------------------------------------------------ internals

    private void requireView(Session session) {
        session.requireAny(Permission.TRANSACTION_VIEW_ALL, Permission.TRANSACTION_VIEW_OWN);
    }

    /** null = may see everything; otherwise the user's own id. */
    private static Long scope(Session session) {
        return session.has(Permission.TRANSACTION_VIEW_ALL) ? null : session.userId();
    }

    private Query toQuery(Session session, HistoryFilter filter) {
        HistoryFilter f = filter == null ? HistoryFilter.none() : filter;
        if (f.from() != null && f.to() != null && f.from().isAfter(f.to())) {
            throw new ValidationException("The start date is after the end date.");
        }
        return new Query(trim(f.search()), trim(f.student()), trim(f.book()),
                f.status() == null ? null : f.status().name(),
                f.from() == null ? null : f.from().toString(), f.to() == null ? null : f.to().toString(),
                today().toString(), scope(session),
                (f.sort() == null ? HistorySort.NEWEST : f.sort()).orderBy);
    }

    private static HistoryEntry toEntry(HistoryRow r, LocalDate today) {
        LocalDate due = LocalDate.parse(r.dueDate());
        LoanStatus status;
        int daysLate;
        switch (r.itemStatus()) {
            case "ACTIVE" -> {
                daysLate = (int) Math.max(0, ChronoUnit.DAYS.between(due, today));
                status = daysLate > 0 ? LoanStatus.OVERDUE : LoanStatus.ACTIVE;
            }
            case "RETURNED" -> {
                status = LoanStatus.RETURNED;
                daysLate = lateness(due, r.returnDate());
            }
            case "LOST" -> {
                status = LoanStatus.LOST;
                daysLate = lateness(due, r.returnDate());
            }
            default -> {
                status = LoanStatus.REVERSED;
                daysLate = 0;
            }
        }
        ReturnCondition condition = r.returnCondition() == null ? null : ReturnCondition.valueOf(r.returnCondition());
        String processedBy = r.returnedBy() != null ? r.returnedBy() : r.issuedBy();
        return new HistoryEntry(r.itemId(), r.transactionId(), code(r.transactionId()), r.studentNo(),
                StudentRules.displayName(r.lastName(), r.firstName(), r.middleName()), bookCode(r.bookId()),
                r.bookTitle(), r.copyCode(), r.issueDate(), r.dueDate(), r.returnDate(), status, condition, daysLate,
                r.issuedBy(), r.returnedBy(), processedBy, r.returnNotes());
    }

    private static int lateness(LocalDate due, String returnDate) {
        return returnDate == null ? 0 : (int) Math.max(0, ChronoUnit.DAYS.between(due, LocalDate.parse(returnDate)));
    }

    public static String code(long transactionId) {
        return String.format("T%06d", transactionId);
    }

    public static String bookCode(long bookId) {
        return String.format("B%06d", bookId);
    }

    public static String statusLabel(LoanStatus s) {
        return switch (s) {
            case ACTIVE -> "On loan";
            case OVERDUE -> "Overdue";
            case RETURNED -> "Returned";
            case LOST -> "Lost";
            case REVERSED -> "Reversed";
        };
    }

    public static String conditionLabel(ReturnCondition c) {
        return switch (c) {
            case GOOD -> "Good";
            case MINOR_DAMAGE -> "Minor damage";
            case DAMAGED -> "Damaged";
            case LOST -> "Lost";
        };
    }

    private static String actionLabel(String action) {
        return "REVERSE".equals(action) ? "Reversed" : action;
    }

    /** Stored times are UTC; people see local time. */
    private static String stamp(String utcIso) {
        try {
            return LocalDateTime.ofInstant(Instant.parse(utcIso), ZoneId.systemDefault()).format(STAMP);
        } catch (RuntimeException e) {
            return utcIso;
        }
    }

    private static String describe(HistoryFilter filter) {
        if (filter == null) return "none";
        List<String> parts = new ArrayList<>();
        if (filter.search() != null && !filter.search().isBlank()) parts.add("search=" + filter.search().trim());
        if (filter.student() != null && !filter.student().isBlank()) parts.add("student=" + filter.student().trim());
        if (filter.book() != null && !filter.book().isBlank()) parts.add("book=" + filter.book().trim());
        if (filter.status() != null) parts.add("status=" + filter.status());
        if (filter.from() != null) parts.add("from=" + filter.from());
        if (filter.to() != null) parts.add("to=" + filter.to());
        return parts.isEmpty() ? "none" : String.join(" ", parts);
    }

    /** {"k":"v",...} from alternating keys and values; null values become JSON null. */
    static String json(String... keyValues) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < keyValues.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append(quote(keyValues[i])).append(':');
            sb.append(keyValues[i + 1] == null ? "null" : quote(keyValues[i + 1]));
        }
        return sb.append('}').toString();
    }

    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch)); else sb.append(ch);
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
    }
}
