package com.librarymanagement.services;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.ReportRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.reports.CsvReportWriter;
import com.librarymanagement.reports.PdfReportWriter;
import com.librarymanagement.reports.ReportDocument;
import com.librarymanagement.reports.ReportDocument.Column;
import com.librarymanagement.reports.ReportDocument.Stat;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.StudentRules;
import com.librarymanagement.validation.ValidationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds the reports and saves them as CSV or PDF. Reports are made entirely from the local database. A report is
 * built once into a {@link ReportDocument}; the screen shows that document and the exports write that same
 * document, so what a person sees is exactly what they save.
 *
 * Reports contain only what they need: student ID and name, never contact details. Overdue is only ever reported
 * as days; no fines are calculated anywhere.
 */
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    /** A report with more rows than this is refused; choose a shorter date range. */
    public static final int MAX_ROWS = 50_000;
    /** "Most" and "least" lists show this many entries. */
    public static final int TOP_N = 50;
    public static final int MAX_RANGE_DAYS = 3660;
    public static final int MAX_DAILY_DAYS = 366;

    public enum Format {
        CSV("csv", "CSV"), PDF("pdf", "PDF");

        private final String extension;
        private final String label;

        Format(String extension, String label) {
            this.extension = extension;
            this.label = label;
        }

        public String extension() { return extension; }
        public String label()     { return label; }
    }

    /** @param from first day (inclusive) and {@code to} last day (inclusive); ignored by reports without a range */
    public record Request(ReportType type, LocalDate from, LocalDate to, Long studentId) {
        public static Request of(ReportType type) { return new Request(type, null, null, null); }
        public static Request ofRange(ReportType type, LocalDate from, LocalDate to) { return new Request(type, from, to, null); }
    }

    private final DatabaseManager db;
    private final ReportRepository reports;
    private final SettingsRepository settings;
    private final AuditRepository audit;
    private final Clock clock;
    private final Path defaultFolder;

    public ReportService(DatabaseManager db, ReportRepository reports, SettingsRepository settings,
                         AuditRepository audit, Clock clock, Path defaultFolder) {
        this.db = db;
        this.reports = reports;
        this.settings = settings;
        this.audit = audit;
        this.clock = clock;
        this.defaultFolder = defaultFolder.toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ generating

    public LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneId.systemDefault());
    }

    /** Builds a report. @throws ValidationException when the date range or student is not acceptable */
    public ReportDocument generate(Session session, Request request) {
        session.require(Permission.REPORT_VIEW);
        ReportType type = request.type();
        if (type == null) throw new ValidationException("Choose a report.");
        LocalDate from = request.from();
        LocalDate to = request.to();
        if (type.usesRange()) checkRange(type, from, to);
        if (type.usesStudent() && request.studentId() == null) throw new ValidationException("Choose a student.");

        try {
            return db.inTransaction(c -> {
                Settings prefs = SettingsService.read(settings, c);
                Context ctx = new Context(c, type, prefs.libraryName(), session.fullName(), today(), from, to,
                        request.studentId());
                ReportDocument doc = build(ctx);
                audit.append(c, session.userId(), "REPORT_GENERATED", "report", type.name(),
                        "Generated \"" + type.title() + "\"" + (doc.period().isBlank() ? "" : " (" + doc.period() + ")")
                                + ": " + doc.rowCount() + " rows.");
                return doc;
            });
        } catch (ValidationException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Report {} failed", type, e);
            throw new BusinessRuleException("The report could not be generated. Please try again.");
        }
    }

    private static void checkRange(ReportType type, LocalDate from, LocalDate to) {
        if (from == null || to == null) throw new ValidationException("Choose the first and last day of the period.");
        if (from.isAfter(to)) throw new ValidationException("The first day must not be after the last day.");
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > MAX_RANGE_DAYS) throw new ValidationException("The period can be at most 10 years.");
        if (type == ReportType.CIRCULATION_DAILY && days > MAX_DAILY_DAYS) {
            throw new ValidationException("The daily report can cover at most " + MAX_DAILY_DAYS
                    + " days. Choose a shorter period, or use the monthly report.");
        }
    }

    /** Everything one report needs while it is being built. */
    private record Context(java.sql.Connection c, ReportType type, String library, String by, LocalDate today,
                           LocalDate from, LocalDate to, Long studentId) {
        String fromIso() { return from.toString(); }
        String toIso()   { return to.toString(); }
    }

    private ReportDocument build(Context x) throws SQLException {
        return switch (x.type()) {
            case INVENTORY_COMPLETE -> inventory(x);
            case INVENTORY_AVAILABLE -> available(x);
            case INVENTORY_BORROWED -> borrowed(x);
            case INVENTORY_DAMAGED -> copiesWithStatus(x, "DAMAGED");
            case INVENTORY_LOST -> copiesWithStatus(x, "LOST");
            case INVENTORY_BY_CATEGORY -> byCategory(x);
            case CIRCULATION_DAILY -> daily(x);
            case CIRCULATION_MONTHLY -> monthly(x);
            case CIRCULATION_RETURNS -> returns(x);
            case CIRCULATION_MOST_BORROWED -> mostBorrowed(x);
            case CIRCULATION_LEAST_BORROWED -> leastBorrowed(x);
            case STUDENTS_REGISTERED -> registered(x);
            case STUDENTS_HISTORY -> history(x);
            case STUDENTS_MOST_ACTIVE -> mostActive(x);
            case STUDENTS_OVERDUE -> studentsOverdue(x);
            case OVERDUE_CURRENT -> overdueCurrent(x);
            case OVERDUE_DURATION -> overdueDuration(x);
        };
    }

    // ------------------------------------------------------------------ inventory

    private ReportDocument inventory(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.inventory(x.c(), MAX_ROWS + 1));
        return document(x, asOf(x), "", List.of(
                Column.text("Title", 26), Column.text("Author", 18), Column.text("Category", 12),
                Column.text("ISBN", 11), Column.number("Copies", 6), Column.number("Available", 7),
                Column.number("Borrowed", 7), Column.number("Damaged", 7), Column.number("Lost", 5),
                Column.number("Maintenance", 8), Column.text("Status", 8)), raw,
                List.of(stat("Titles", raw.size()), stat("Copies", sum(raw, 4)), stat("Available", sum(raw, 5)),
                        stat("Borrowed", sum(raw, 6)), stat("Damaged", sum(raw, 7)), stat("Lost", sum(raw, 8))), "");
    }

    private ReportDocument available(Context x) throws SQLException {
        List<List<String>> rows = capped(reports.availableCopies(x.c(), MAX_ROWS + 1));
        Set<String> titles = new HashSet<>();
        for (List<String> r : rows) titles.add(r.get(1) + "\u0000" + r.get(2));
        return document(x, asOf(x), "", List.of(Column.text("Copy", 10), Column.text("Title", 34),
                        Column.text("Author", 24), Column.text("Category", 16)), rows,
                List.of(stat("Available copies", rows.size()), stat("Titles with an available copy", titles.size())), "");
    }

    private ReportDocument borrowed(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.borrowedCopies(x.c(), x.today().toString(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        Set<String> students = new HashSet<>();
        int overdue = 0;
        for (List<String> r : raw) {
            students.add(r.get(2));
            if ("Overdue".equals(r.get(8))) overdue++;
            rows.add(List.of(r.get(0), r.get(1), r.get(2), name(r, 3), DisplayFormats.date(r.get(6)),
                    DisplayFormats.date(r.get(7)), r.get(8)));
        }
        return document(x, asOf(x), "", List.of(Column.text("Copy", 9), Column.text("Title", 28),
                        Column.text("Student ID", 11), Column.text("Student", 20), Column.text("Issued", 11),
                        Column.text("Due", 11), Column.text("Status", 9)), rows,
                List.of(stat("Copies on loan", raw.size()), stat("Overdue", overdue), stat("Students", students.size())), "");
    }

    private ReportDocument copiesWithStatus(Context x, String status) throws SQLException {
        List<List<String>> raw = capped(reports.copiesByStatus(x.c(), status, MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        Set<String> titles = new HashSet<>();
        for (List<String> r : raw) {
            titles.add(r.get(1) + "\u0000" + r.get(2));
            rows.add(List.of(r.get(0), r.get(1), r.get(2), r.get(3), localDate(r.get(4)), r.get(5)));
        }
        String word = "DAMAGED".equals(status) ? "Damaged" : "Lost";
        return document(x, asOf(x), "", List.of(Column.text("Copy", 9), Column.text("Title", 28),
                        Column.text("Author", 20), Column.text("Category", 13), Column.text("Acquired", 11),
                        Column.text("Notes", 20)), rows,
                List.of(stat(word + " copies", raw.size()), stat("Titles affected", titles.size())), "");
    }

    private ReportDocument byCategory(Context x) throws SQLException {
        List<List<String>> rows = capped(reports.byCategory(x.c(), MAX_ROWS + 1));
        return document(x, asOf(x), "", List.of(Column.text("Category", 24), Column.number("Titles", 9),
                        Column.number("Copies", 9), Column.number("Available", 10), Column.number("Borrowed", 10),
                        Column.number("Damaged", 10), Column.number("Lost", 8)), rows,
                List.of(stat("Categories", rows.size()), stat("Titles", sum(rows, 1)), stat("Copies", sum(rows, 2)),
                        stat("Available", sum(rows, 3))), "Archived books are not counted.");
    }

    // ------------------------------------------------------------------ circulation

    private ReportDocument daily(Context x) throws SQLException {
        Map<String, List<String>> byDate = new TreeMap<>();
        for (List<String> r : reports.activityByDay(x.c(), x.fromIso(), x.toIso())) byDate.put(r.get(0), r);
        List<List<String>> rows = new ArrayList<>();
        int loans = 0, issued = 0, returned = 0, lost = 0, busiest = 0;
        LocalDate busiestDay = null;
        for (LocalDate d = x.from(); !d.isAfter(x.to()); d = d.plusDays(1)) {
            List<String> r = byDate.get(d.toString());
            int l = r == null ? 0 : num(r.get(1)), i = r == null ? 0 : num(r.get(2));
            int ret = r == null ? 0 : num(r.get(3)), lo = r == null ? 0 : num(r.get(4));
            loans += l; issued += i; returned += ret; lost += lo;
            if (i > busiest) { busiest = i; busiestDay = d; }
            rows.add(List.of(DisplayFormats.date(d), String.valueOf(l), String.valueOf(i), String.valueOf(ret),
                    String.valueOf(lo)));
        }
        List<Stat> summary = new ArrayList<>(List.of(new Stat("Loans", String.valueOf(loans)),
                new Stat("Books issued", String.valueOf(issued)), new Stat("Books returned", String.valueOf(returned)),
                new Stat("Books lost", String.valueOf(lost))));
        if (busiestDay != null) summary.add(new Stat("Busiest day", DisplayFormats.date(busiestDay) + " (" + busiest + " books)"));
        return document(x, range(x), "", List.of(Column.text("Date", 16), Column.number("Loans", 10),
                Column.number("Books issued", 12), Column.number("Books returned", 12),
                Column.number("Books lost", 10)), rows, summary,
                "A loan is one visit by one student; it can include several books.");
    }

    private ReportDocument monthly(Context x) throws SQLException {
        Map<String, List<String>> byMonth = new TreeMap<>();
        for (List<String> r : reports.activityByMonth(x.c(), x.fromIso(), x.toIso())) byMonth.put(r.get(0), r);
        List<List<String>> rows = new ArrayList<>();
        int issued = 0, returned = 0, lost = 0;
        for (YearMonth m = YearMonth.from(x.from()); !m.isAfter(YearMonth.from(x.to())); m = m.plusMonths(1)) {
            List<String> r = byMonth.get(m.toString());
            int i = r == null ? 0 : num(r.get(2)), ret = r == null ? 0 : num(r.get(3)), lo = r == null ? 0 : num(r.get(4));
            issued += i; returned += ret; lost += lo;
            rows.add(List.of(monthName(m), r == null ? "0" : r.get(1), String.valueOf(i), String.valueOf(ret),
                    String.valueOf(lo)));
        }
        List<String> totals = reports.loanTotals(x.c(), x.fromIso(), x.toIso());
        return document(x, range(x), "", List.of(Column.text("Month", 18), Column.number("Borrowers", 11),
                        Column.number("Books issued", 12), Column.number("Books returned", 12),
                        Column.number("Books lost", 10)), rows,
                List.of(new Stat("Books issued", String.valueOf(issued)), new Stat("Books returned", String.valueOf(returned)),
                        new Stat("Books lost", String.valueOf(lost)),
                        new Stat("Different borrowers", totals.get(2))),
                "Months at the start or end of the period count only the selected days.");
    }

    private ReportDocument returns(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.returns(x.c(), x.fromIso(), x.toIso(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        int late = 0, damaged = 0, lost = 0;
        for (List<String> r : raw) {
            ReturnCondition condition = ReturnCondition.valueOf(r.get(9));
            int daysLate = num(r.get(8));
            if (daysLate > 0) late++;
            if (condition == ReturnCondition.DAMAGED || condition == ReturnCondition.MINOR_DAMAGE) damaged++;
            if (condition == ReturnCondition.LOST) lost++;
            rows.add(List.of(DisplayFormats.date(r.get(0)), r.get(1), name(r, 2), r.get(5), r.get(6),
                    DisplayFormats.date(r.get(7)), String.valueOf(daysLate), TransactionService.conditionLabel(condition)));
        }
        return document(x, range(x), "", List.of(Column.text("Returned", 11), Column.text("Student ID", 11),
                        Column.text("Student", 18), Column.text("Title", 26), Column.text("Copy", 8),
                        Column.text("Due", 11), Column.number("Days late", 8), Column.text("Condition", 12)), rows,
                List.of(stat("Returns recorded", raw.size()), stat("Returned late", late),
                        stat("Returned damaged", damaged), stat("Marked lost", lost)), "");
    }

    private ReportDocument mostBorrowed(Context x) throws SQLException {
        List<List<String>> raw = reports.mostBorrowed(x.c(), x.fromIso(), x.toIso(), TOP_N);
        List<String> totals = reports.loanTotals(x.c(), x.fromIso(), x.toIso());
        String note = num(totals.get(1)) > raw.size() ? "Showing the " + raw.size() + " most borrowed titles of "
                + totals.get(1) + " borrowed in the period." : "";
        return document(x, range(x), "", rankedTitleColumns(), ranked(raw),
                List.of(new Stat("Books borrowed", totals.get(0)), new Stat("Titles borrowed", totals.get(1)),
                        new Stat("Different borrowers", totals.get(2))), note);
    }

    private ReportDocument leastBorrowed(Context x) throws SQLException {
        List<List<String>> raw = reports.leastBorrowed(x.c(), x.fromIso(), x.toIso(), TOP_N);
        List<String> totals = reports.loanTotals(x.c(), x.fromIso(), x.toIso());
        int never = reports.unborrowedTitles(x.c(), x.fromIso(), x.toIso());
        String note = "Showing up to " + TOP_N + " titles with the fewest loans, never-borrowed titles first. "
                + "Archived books are not included.";
        return document(x, range(x), "", rankedTitleColumns(), ranked(raw),
                List.of(new Stat("Books borrowed", totals.get(0)), new Stat("Titles borrowed", totals.get(1)),
                        new Stat("Titles never borrowed", String.valueOf(never))), note);
    }

    private static List<Column> rankedTitleColumns() {
        return List.of(Column.number("#", 5), Column.text("Title", 32), Column.text("Author", 22),
                Column.text("Category", 16), Column.number("Times borrowed", 12), Column.number("Different borrowers", 13));
    }

    private static List<List<String>> ranked(List<List<String>> raw) {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            List<String> r = raw.get(i);
            rows.add(List.of(String.valueOf(i + 1), r.get(0), r.get(1), r.get(2), r.get(3), r.get(4)));
        }
        return rows;
    }

    // ------------------------------------------------------------------ students

    private ReportDocument registered(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.registered(x.c(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        int active = 0;
        for (List<String> r : raw) {
            boolean on = "ACTIVE".equals(r.get(7));
            if (on) active++;
            rows.add(List.of(r.get(0), name(r, 1), r.get(4), r.get(5), r.get(6), on ? "Active" : "Inactive",
                    localDate(r.get(8))));
        }
        return document(x, asOf(x), "", List.of(Column.text("Student ID", 12), Column.text("Name", 24),
                        Column.text("Program / strand", 18), Column.text("Grade", 8), Column.text("Section", 9),
                        Column.text("Status", 9), Column.text("Registered", 12)), rows,
                List.of(stat("Students", raw.size()), stat("Active", active), stat("Inactive", raw.size() - active)),
                "Contact details are not included in reports.");
    }

    private ReportDocument history(Context x) throws SQLException {
        List<String> head = reports.studentHeader(x.c(), x.studentId());
        if (head.isEmpty()) throw new ValidationException("That student could not be found.");
        String subject = name(head, 1) + " (" + head.get(0) + "), grade " + head.get(4) + " " + head.get(5);
        List<List<String>> raw = capped(reports.studentHistory(x.c(), x.studentId(), x.fromIso(), x.toIso(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        int returned = 0, onLoan = 0, overdue = 0, lost = 0;
        for (List<String> r : raw) {
            String status;
            switch (r.get(5)) {
                case "RETURNED" -> { status = "Returned"; returned++; }
                case "LOST" -> { status = "Lost"; lost++; }
                default -> {
                    boolean late = r.get(3).compareTo(x.today().toString()) < 0;
                    status = late ? "Overdue" : "On loan";
                    onLoan++;
                    if (late) overdue++;
                }
            }
            String condition = r.get(6).isEmpty() ? "" : TransactionService.conditionLabel(ReturnCondition.valueOf(r.get(6)));
            rows.add(List.of(DisplayFormats.date(r.get(0)), r.get(1), r.get(2), DisplayFormats.date(r.get(3)),
                    r.get(4).isEmpty() ? "-" : DisplayFormats.date(r.get(4)), status, condition));
        }
        return document(x, range(x), subject, List.of(Column.text("Issued", 11), Column.text("Title", 32),
                        Column.text("Copy", 9), Column.text("Due", 11), Column.text("Returned", 11),
                        Column.text("Status", 10), Column.text("Condition", 12)), rows,
                List.of(stat("Books borrowed", raw.size()), stat("Returned", returned), stat("On loan now", onLoan),
                        stat("Overdue now", overdue), stat("Lost", lost)), "Loans are listed by the date they were issued.");
    }

    private ReportDocument mostActive(Context x) throws SQLException {
        List<List<String>> raw = reports.activeBorrowers(x.c(), x.fromIso(), x.toIso(), TOP_N);
        List<String> totals = reports.loanTotals(x.c(), x.fromIso(), x.toIso());
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            List<String> r = raw.get(i);
            rows.add(List.of(String.valueOf(i + 1), r.get(0), name(r, 1), r.get(4), r.get(5), r.get(6), r.get(7)));
        }
        String note = num(totals.get(2)) > raw.size() ? "Showing the " + raw.size() + " most active of "
                + totals.get(2) + " students who borrowed in the period." : "";
        return document(x, range(x), "", List.of(Column.number("#", 5), Column.text("Student ID", 12),
                        Column.text("Name", 24), Column.text("Grade", 8), Column.text("Section", 9),
                        Column.number("Books borrowed", 12), Column.number("On loan now", 11)), rows,
                List.of(new Stat("Students who borrowed", totals.get(2)), new Stat("Books borrowed", totals.get(0))), note);
    }

    private ReportDocument studentsOverdue(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.studentsWithOverdue(x.c(), x.today().toString(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        int books = 0;
        long longest = 0;
        for (List<String> r : raw) {
            long days = ChronoUnit.DAYS.between(LocalDate.parse(r.get(7)), x.today());
            books += num(r.get(6));
            longest = Math.max(longest, days);
            rows.add(List.of(r.get(0), name(r, 1), r.get(4), r.get(5), r.get(6), DisplayFormats.date(r.get(7)),
                    String.valueOf(days)));
        }
        return document(x, asOf(x), "", List.of(Column.text("Student ID", 12), Column.text("Name", 24),
                        Column.text("Grade", 8), Column.text("Section", 9), Column.number("Overdue books", 12),
                        Column.text("Oldest due date", 14), Column.number("Longest overdue (days)", 14)), rows,
                List.of(stat("Students with overdue books", raw.size()), stat("Overdue books", books),
                        new Stat("Longest overdue (days)", String.valueOf(longest))),
                "Overdue means past the due date and not yet returned. No fines are calculated.");
    }

    // ------------------------------------------------------------------ overdue

    private ReportDocument overdueCurrent(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.overdueBooks(x.c(), x.today().toString(), MAX_ROWS + 1));
        List<List<String>> rows = new ArrayList<>();
        Set<String> students = new HashSet<>();
        long total = 0;
        int longest = 0;
        for (List<String> r : raw) {
            int days = num(r.get(8));
            students.add(r.get(0));
            total += days;
            longest = Math.max(longest, days);
            rows.add(List.of(r.get(0), name(r, 1), r.get(4), r.get(5), DisplayFormats.date(r.get(6)),
                    DisplayFormats.date(r.get(7)), String.valueOf(days)));
        }
        return document(x, asOf(x), "", List.of(Column.text("Student ID", 11), Column.text("Student", 20),
                        Column.text("Title", 28), Column.text("Copy", 8), Column.text("Issued", 11),
                        Column.text("Due", 11), Column.number("Days overdue", 10)), rows,
                List.of(stat("Overdue books", raw.size()), stat("Students", students.size()),
                        new Stat("Longest overdue (days)", String.valueOf(longest)),
                        new Stat("Average overdue (days)", average(total, raw.size()))),
                "Overdue means past the due date and not yet returned. No fines are calculated.");
    }

    private ReportDocument overdueDuration(Context x) throws SQLException {
        List<List<String>> raw = capped(reports.overdueDays(x.c(), x.today().toString(), MAX_ROWS + 1));
        String[] labels = {"1 to 7 days", "8 to 14 days", "15 to 30 days", "31 to 60 days", "More than 60 days"};
        int[] limits = {7, 14, 30, 60, Integer.MAX_VALUE};
        int[] books = new int[labels.length];
        List<Set<String>> students = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) students.add(new HashSet<>());
        Set<String> allStudents = new HashSet<>();
        long total = 0;
        int longest = 0;
        for (List<String> r : raw) {
            int days = num(r.get(1));
            total += days;
            longest = Math.max(longest, days);
            allStudents.add(r.get(0));
            int band = 0;
            while (days > limits[band]) band++;
            books[band]++;
            students.get(band).add(r.get(0));
        }
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            rows.add(List.of(labels[i], String.valueOf(books[i]), String.valueOf(students.get(i).size())));
        }
        return document(x, asOf(x), "", List.of(Column.text("Overdue for", 24), Column.number("Books", 12),
                        Column.number("Students", 12)), rows,
                List.of(stat("Overdue books", raw.size()), stat("Students", allStudents.size()),
                        new Stat("Longest overdue (days)", String.valueOf(longest)),
                        new Stat("Average overdue (days)", average(total, raw.size()))),
                "A student with books in different bands is counted in each band, and once in the summary.");
    }

    // ------------------------------------------------------------------ saving

    /** The folder the save dialog should start in: the chosen report folder, or the application's own. Null if neither works. */
    public Path defaultFolder(Session session) {
        session.require(Permission.REPORT_VIEW);
        String custom = db.inTransactionless(c -> SettingsService.read(settings, c)).reportDirectory();
        if (!custom.isBlank()) {
            try {
                Path p = Path.of(custom).toAbsolutePath().normalize();
                if (Files.isDirectory(p) && Files.isWritable(p)) return p;
            } catch (RuntimeException ignored) {
                // fall through to the default folder
            }
        }
        try {
            Files.createDirectories(defaultFolder);
            return defaultFolder;
        } catch (IOException e) {
            return null;
        }
    }

    /** For example {@code overdue-duration-summary-20261205-190000.pdf}. */
    public String suggestedFileName(ReportDocument doc, Format format) {
        String slug = doc.title().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .format(LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()));
        return slug + "-" + stamp + "." + format.extension();
    }

    /**
     * Saves a report. The file is written completely before it replaces anything, so a failure never leaves a
     * half-written report. A file name without the right extension gets it added.
     *
     * @return the file that was written
     */
    public Path export(Session session, ReportDocument doc, Format format, Path target) {
        session.require(Permission.REPORT_VIEW);
        Path file = target.toAbsolutePath().normalize();
        if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith("." + format.extension())) {
            file = file.resolveSibling(file.getFileName() + "." + format.extension());
        }
        Path temp = file.resolveSibling(file.getFileName() + ".partial");
        try {
            try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                if (format == Format.CSV) new CsvReportWriter().write(doc, out);
                else new PdfReportWriter().write(doc, out);
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.error("Could not save report {}", doc.title(), e);
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // nothing more to do
            }
            throw new BusinessRuleException("The report could not be saved. Check that the folder exists, is not "
                    + "read-only, and that the file is not open in another program.");
        }
        Path saved = file;
        try {
            db.inTransaction(c -> {
                audit.append(c, session.userId(), "REPORT_EXPORTED", "report", null,
                        "Exported \"" + doc.title() + "\" as " + format.label() + " (" + doc.rowCount() + " rows): "
                                + saved.getFileName() + ".");
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("Report saved but could not be written to the audit log: {}", e.toString());
        }
        return saved;
    }

    // ------------------------------------------------------------------ helpers

    private ReportDocument document(Context x, String period, String subject, List<Column> columns,
                                    List<List<String>> rows, List<Stat> summary, String note) {
        String generated = DisplayFormats.dateTime(clock.instant().truncatedTo(ChronoUnit.SECONDS).toString());
        return new ReportDocument(x.type().title(), x.library(), generated, x.by(), period, subject, columns,
                List.copyOf(rows), List.copyOf(summary), note);
    }

    private static String range(Context x) {
        return DisplayFormats.date(x.from()) + " to " + DisplayFormats.date(x.to());
    }

    private static String asOf(Context x) {
        return "As of " + DisplayFormats.date(x.today());
    }

    private static List<List<String>> capped(List<List<String>> rows) {
        if (rows.size() > MAX_ROWS) {
            throw new ValidationException("This report has more than " + MAX_ROWS
                    + " rows. Choose a shorter period to make it smaller.");
        }
        return rows;
    }

    /** The display name from three cells (last, first, middle) starting at {@code at}. */
    private static String name(List<String> row, int at) {
        return StudentRules.displayName(row.get(at), row.get(at + 1), row.get(at + 2));
    }

    /** A stored UTC timestamp as a date in the chosen format, in local time. */
    private static String localDate(String utcIso) {
        if (utcIso == null || utcIso.isBlank()) return "";
        try {
            return DisplayFormats.date(LocalDate.ofInstant(Instant.parse(utcIso.trim()), ZoneId.systemDefault()));
        } catch (RuntimeException e) {
            return utcIso;
        }
    }

    private static String average(long total, int count) {
        return count == 0 ? "0" : String.valueOf(Math.round((double) total / count));
    }

    private static int num(String value) {
        return value == null || value.isBlank() ? 0 : Integer.parseInt(value.trim());
    }

    private static int sum(List<List<String>> rows, int column) {
        int total = 0;
        for (List<String> r : rows) total += num(r.get(column));
        return total;
    }

    private static Stat stat(String label, int value) {
        return new Stat(label, String.valueOf(value));
    }

    private static String monthName(YearMonth m) {
        Month month = m.getMonth();
        return month.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + m.getYear();
    }
}
