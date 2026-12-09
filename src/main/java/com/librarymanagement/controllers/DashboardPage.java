package com.librarymanagement.controllers;

import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.navigation.Page;
import com.librarymanagement.navigation.PageIntent;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.DashboardService;
import com.librarymanagement.services.DashboardService.DashboardData;
import com.librarymanagement.services.DashboardService.DueLine;
import com.librarymanagement.services.DashboardService.Stats;
import com.librarymanagement.services.TransactionService;
import com.librarymanagement.ui.EmptyState;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.StatCard;
import com.librarymanagement.ui.StatusBadge;
import com.librarymanagement.ui.StatusBadge.Kind;
import com.librarymanagement.utils.GlobalExceptionHandler;
import com.librarymanagement.utils.DisplayFormats;
import javafx.concurrent.Task;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.NumberFormat;
import java.util.List;
import java.util.function.Function;

/**
 * The dashboard: six statistics, quick actions and the lists that matter day to day. Every number and row comes
 * from the database through {@link DashboardService}, which also decides which sections this user may see.
 * It reloads each time the page is opened, and the Refresh button reloads it on demand.
 */
public final class DashboardPage {

    private static final Logger log = LoggerFactory.getLogger(DashboardPage.class);

    private final AppShell shell;
    private final Session session;
    private final DashboardService service;

    private final StatCard books = new StatCard("Total Books", Icon.BOOK);
    private final StatCard copies = new StatCard("Available Copies", Icon.CHECK);
    private final StatCard students = new StatCard("Registered Students", Icon.PEOPLE);
    private final StatCard issued = new StatCard("Currently Issued", Icon.ISSUE);
    private final StatCard overdue = new StatCard("Overdue Books", Icon.WARNING);
    private final StatCard damaged = new StatCard("Damaged Copies", Icon.INFO);
    private final VBox sections = new VBox(16);
    private final VBox body = new VBox(16);
    private final Button refresh = new Button("Refresh");
    private int loadToken;

    private DashboardPage(AppShell shell, Session session, DashboardService service) {
        this.shell = shell;
        this.session = session;
        this.service = service;
    }

    public static Node build(AppShell shell, Session session, DashboardService service) {
        return new DashboardPage(shell, session, service).create();
    }

    private Node create() {
        refresh.setOnAction(e -> load());
        shell.setActions(refresh);

        GridPane stats = new GridPane();
        stats.setHgap(14);
        stats.setVgap(14);
        for (int i = 0; i < 3; i++) {
            ColumnConstraints col = new ColumnConstraints();
            col.setPercentWidth(100.0 / 3);
            col.setHgrow(Priority.ALWAYS);
            stats.getColumnConstraints().add(col);
        }
        StatCard[] cards = {books, copies, students, issued, overdue, damaged};
        for (int i = 0; i < cards.length; i++) {
            cards[i].setMaxWidth(Double.MAX_VALUE);
            stats.add(cards[i], i % 3, i / 3);
        }

        body.getChildren().addAll(stats);
        Node actions = quickActions();
        if (actions != null) body.getChildren().add(actions);
        body.getChildren().add(sections);

        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        load();
        return scroll;
    }

    // ------------------------------------------------------------------ quick actions

    private Node quickActions() {
        HBox row = new HBox(10);
        row.setAlignment(Pos.CENTER_LEFT);
        if (session.has(Permission.CIRCULATION_ISSUE)) {
            row.getChildren().add(action("Issue Book", Icon.ISSUE, true, () -> shell.navigate(Page.ISSUE)));
        }
        if (session.has(Permission.CIRCULATION_RETURN)) {
            row.getChildren().add(action("Return Book", Icon.RETURN, false, () -> shell.navigate(Page.RETURN)));
        }
        if (session.has(Permission.BOOK_MANAGE)) {
            row.getChildren().add(action("Add Book", Icon.PLUS, false,
                    () -> shell.navigate(Page.BOOKS, PageIntent.OPEN_ADD_DIALOG)));
        }
        if (session.has(Permission.STUDENT_MANAGE)) {
            row.getChildren().add(action("Add Student", Icon.PLUS, false,
                    () -> shell.navigate(Page.STUDENTS, PageIntent.OPEN_ADD_DIALOG)));
        }
        if (session.has(Permission.REPORT_VIEW)) {
            row.getChildren().add(action("Generate Report", Icon.CHART, false, () -> shell.navigate(Page.REPORTS)));
        }
        return row.getChildren().isEmpty() ? null : row;
    }

    private static Button action(String text, Icon icon, boolean primary, Runnable onClick) {
        Button b = new Button(text, icon.view(16));
        if (primary) b.getStyleClass().add("primary");
        b.setOnAction(e -> onClick.run());
        return b;
    }

    // ------------------------------------------------------------------ loading

    private void load() {
        int token = ++loadToken;
        refresh.setDisable(true);
        Task<DashboardData> task = new Task<>() {
            @Override protected DashboardData call() {
                return service.load(session);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            refresh.setDisable(false);
            show(task.getValue());
        });
        task.setOnFailed(e -> {
            if (token != loadToken) return;
            refresh.setDisable(false);
            log.error("Could not load the dashboard", task.getException());
            sections.getChildren().setAll(EmptyState.error(GlobalExceptionHandler.userMessage(task.getException())));
        });
        Thread thread = new Thread(task, "load-dashboard");
        thread.setDaemon(true);
        thread.start();
    }

    private void show(DashboardData d) {
        Stats s = d.stats();
        NumberFormat n = NumberFormat.getIntegerInstance();
        books.setValue(n.format(s.totalBooks()));
        copies.setValue(n.format(s.availableCopies()));
        students.setValue(n.format(s.students()));
        issued.setValue(n.format(s.currentlyIssued()));
        overdue.setValue(n.format(s.overdue()));
        damaged.setValue(n.format(s.damaged()));

        sections.getChildren().clear();
        if (d.overdue() != null && d.dueSoon() != null) {
            sections.getChildren().add(twoColumns(overduePanel(d), dueSoonPanel(d)));
        }
        if (d.recentIssues() != null && d.recentReturns() != null) {
            sections.getChildren().add(twoColumns(issuesPanel(d), returnsPanel(d)));
        }
        sections.getChildren().add(activityPanel(d));
    }

    private static Node twoColumns(Node left, Node right) {
        GridPane grid = new GridPane();
        grid.setHgap(16);
        for (int i = 0; i < 2; i++) {
            ColumnConstraints col = new ColumnConstraints();
            col.setPercentWidth(50);
            col.setHgrow(Priority.ALWAYS);
            grid.getColumnConstraints().add(col);
        }
        grid.add(left, 0, 0);
        grid.add(right, 1, 0);
        return grid;
    }

    // ------------------------------------------------------------------ panels

    private Node overduePanel(DashboardData d) {
        var o = d.overdue();
        String summary = o.loans() == 0 ? "Nothing is overdue."
                : o.loans() + (o.loans() == 1 ? " book" : " books") + " overdue from " + o.students()
                + (o.students() == 1 ? " student" : " students") + ". The longest is " + days(o.oldestDaysOverdue()) + " late.";
        return panel("Overdue books", summary, o.items(), l -> row(l.bookTitle(),
                        l.studentName() + " (" + l.studentNo() + ")  |  " + l.copyCode() + "  |  due " + DisplayFormats.date(l.dueDate()),
                        StatusBadge.of(days(l.daysOverdue()), Kind.WARNING)),
                "No overdue books.", o.loans() > o.items().size() ? "Open Return Book to see all " + o.loans() : null,
                Page.RETURN, session.has(Permission.CIRCULATION_RETURN));
    }

    private Node dueSoonPanel(DashboardData d) {
        var due = d.dueSoon();
        String summary = due.loans() == 0 ? "Nothing falls due in the next " + due.windowDays() + " days."
                : due.loans() + (due.loans() == 1 ? " book is" : " books are") + " due within " + due.windowDays() + " days.";
        return panel("Upcoming due dates", summary, due.items(), l -> row(l.bookTitle(),
                        l.studentName() + " (" + l.studentNo() + ")  |  " + l.copyCode() + "  |  due " + DisplayFormats.date(l.dueDate()),
                        StatusBadge.of(dueText(l), l.daysLeft() == 0 ? Kind.WARNING : Kind.INFO)),
                "No upcoming due dates.", due.loans() > due.items().size() ? "Open Return Book to see all " + due.loans() : null,
                Page.RETURN, session.has(Permission.CIRCULATION_RETURN));
    }

    private Node issuesPanel(DashboardData d) {
        String title = d.ownTransactionsOnly() ? "Your recent borrowing transactions" : "Recent borrowing transactions";
        return panel(title, null, d.recentIssues(), l -> row(l.bookTitle(),
                        l.studentName() + " (" + l.studentNo() + ")  |  " + l.copyCode(),
                        quiet(DisplayFormats.date(l.date()))),
                "No books have been issued yet.", null, Page.HISTORY, true);
    }

    private Node returnsPanel(DashboardData d) {
        String title = d.ownTransactionsOnly() ? "Your recent return transactions" : "Recent return transactions";
        return panel(title, null, d.recentReturns(), l -> row(l.bookTitle(),
                        l.studentName() + " (" + l.studentNo() + ")  |  " + l.copyCode() + "  |  " + DisplayFormats.date(l.date()),
                        StatusBadge.of(TransactionService.conditionLabel(l.condition()), conditionKind(l.condition()))),
                "No books have been returned yet.", null, Page.HISTORY, true);
    }

    private Node activityPanel(DashboardData d) {
        String title = d.ownActivityOnly() ? "Your recent activity" : "Recent system activity";
        return panel(title, null, d.activity(), a -> row(a.action() + (a.details().isEmpty() ? "" : ": " + a.details()),
                        a.user(), quiet(a.when())),
                "No activity recorded yet.", null, null, false);
    }

    /**
     * A card with a heading, an optional summary sentence and one row per item.
     * {@code link} opens {@code target} when the user may see it ({@code linkAllowed}).
     */
    private <T> Node panel(String title, String summary, List<T> items, Function<T, Node> rowFactory, String emptyText,
                           String moreText, Page target, boolean linkAllowed) {
        Label heading = new Label(title);
        heading.getStyleClass().add("section-title");
        HBox header = new HBox(heading);
        header.setAlignment(Pos.CENTER_LEFT);
        if (target != null && linkAllowed && shellAllows(target)) {
            Region spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            Button open = new Button("View all");
            open.setOnAction(e -> shell.navigate(target));
            header.getChildren().addAll(spacer, open);
        }

        VBox box = new VBox(10, header);
        if (summary != null) {
            Label s = new Label(summary);
            s.getStyleClass().add("muted");
            s.setWrapText(true);
            box.getChildren().add(s);
        }
        if (items.isEmpty()) {
            Label empty = new Label(emptyText);
            empty.getStyleClass().add("muted");
            box.getChildren().add(empty);
        } else {
            VBox rows = new VBox(0);
            for (T item : items) rows.getChildren().add(rowFactory.apply(item));
            box.getChildren().add(rows);
        }
        if (moreText != null) {
            Label more = new Label(moreText + ".");
            more.getStyleClass().add("muted");
            box.getChildren().add(more);
        }
        box.getStyleClass().addAll("card", "card-tight");
        box.setMaxWidth(Double.MAX_VALUE);
        return box;
    }

    private boolean shellAllows(Page target) {
        return target.isAllowedFor(session);
    }

    /** Two lines on the left (title, detail) and a short marker on the right. */
    private static Node row(String primary, String secondary, Node trailing) {
        Label p = new Label(primary);
        p.getStyleClass().add("info-value");
        p.setWrapText(true);
        Label s = new Label(secondary);
        s.getStyleClass().add("muted");
        s.setWrapText(true);
        VBox text = new VBox(2, p, s);
        HBox.setHgrow(text, Priority.ALWAYS);
        HBox row = new HBox(12, text, trailing);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("dash-row");
        return row;
    }

    private static Label quiet(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("muted");
        return l;
    }

    // ------------------------------------------------------------------ text

    private static String days(int n) {
        return n + (n == 1 ? " day" : " days");
    }

    private static String dueText(DueLine l) {
        return switch (l.daysLeft()) {
            case 0 -> "Due today";
            case 1 -> "Due tomorrow";
            default -> "In " + l.daysLeft() + " days";
        };
    }

    private static Kind conditionKind(ReturnCondition c) {
        return switch (c) {
            case GOOD -> Kind.SUCCESS;
            case MINOR_DAMAGE -> Kind.WARNING;
            case DAMAGED, LOST -> Kind.DANGER;
        };
    }
}
