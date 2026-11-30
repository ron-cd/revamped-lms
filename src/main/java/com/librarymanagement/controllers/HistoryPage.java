package com.librarymanagement.controllers;

import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.TransactionService;
import com.librarymanagement.services.TransactionService.Correction;
import com.librarymanagement.services.TransactionService.HistoryDetails;
import com.librarymanagement.services.TransactionService.HistoryEntry;
import com.librarymanagement.services.TransactionService.HistoryFilter;
import com.librarymanagement.services.TransactionService.HistorySort;
import com.librarymanagement.services.TransactionService.HistoryStatus;
import com.librarymanagement.services.TransactionService.LoanStatus;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.BadgeColumn;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.FormField;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Pager;
import com.librarymanagement.ui.SearchField;
import com.librarymanagement.ui.StatusBadge;
import com.librarymanagement.ui.StatusBadge.Kind;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.GlobalExceptionHandler;
import com.librarymanagement.utils.DisplayFormats;
import javafx.animation.PauseTransition;
import javafx.concurrent.Task;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.time.LocalDate;

/**
 * Transaction History: every loan with search, filters, sorting, details and CSV export.
 * Administrators can also reverse a loan recorded in error (nothing is ever deleted).
 * What each role may see is decided by the service, not here.
 */
public final class HistoryPage {

    private static final Logger log = LoggerFactory.getLogger(HistoryPage.class);
    private static final int PAGE_SIZE = 20;

    private record StatusOption(String label, HistoryStatus value) {
        @Override public String toString() { return label; }
    }

    private record SortOption(String label, HistorySort value) {
        @Override public String toString() { return label; }
    }

    private final Session session;
    private final TransactionService service;

    private final DataTable<HistoryEntry> table = new DataTable<>();
    private final SearchField search = new SearchField("Search by transaction, student, book, copy or staff");
    private final ComboBox<StatusOption> status = new ComboBox<>();
    private final ComboBox<SortOption> sort = new ComboBox<>();
    private final DatePicker from = new DatePicker();
    private final DatePicker to = new DatePicker();
    private final TextField studentFilter = new TextField();
    private final TextField bookFilter = new TextField();
    private final Button clearButton = new Button("Clear filters", Icon.CLOSE.view(14));
    private final Button detailsButton = new Button("View details", Icon.EYE.view(16));
    private final Button exportButton = new Button("Export CSV", Icon.BACKUP.view(16));
    private final Button reverseButton = new Button("Reverse loan", Icon.WARNING.view(16));
    private final Pager pager = new Pager(PAGE_SIZE, page -> load());
    private final PauseTransition debounce = new PauseTransition(Duration.millis(300));
    private final boolean canReverse;
    private boolean resetting;
    private int loadToken;

    private HistoryPage(Session session, TransactionService service) {
        this.session = session;
        this.service = service;
        this.canReverse = session.has(Permission.TRANSACTION_CORRECT);
    }

    public static Node build(Session session, TransactionService service) {
        return new HistoryPage(session, service).create();
    }

    private Node create() {
        table.addTextColumn("Transaction", HistoryEntry::transactionCode);
        table.addTextColumn("Student ID", HistoryEntry::studentNo);
        table.addTextColumn("Student", HistoryEntry::studentName);
        table.addTextColumn("Book", HistoryEntry::bookTitle);
        table.addTextColumn("Copy", HistoryEntry::copyCode);
        table.addTextColumn("Issued", e -> DisplayFormats.date(e.issueDate()));
        table.addTextColumn("Due", e -> DisplayFormats.date(e.dueDate()));
        table.addTextColumn("Returned", e -> DisplayFormats.date(e.returnDate()));
        table.addColumn(BadgeColumn.of("Status", HistoryPage::statusText, e -> statusKind(e.status())));
        table.addTextColumn("Condition", e -> e.condition() == null ? "" : TransactionService.conditionLabel(e.condition()));
        table.addTextColumn("Processed by", HistoryEntry::processedBy);
        table.setEmptyState(Icon.HISTORY, "No transactions found",
                "Loans appear here once books are issued. Try clearing the filters if you expected results.");
        table.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateButtons());
        table.getTable().setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) showDetails(selected());
        });

        status.getItems().addAll(
                new StatusOption("All statuses", null),
                new StatusOption("On loan", HistoryStatus.ACTIVE),
                new StatusOption("Overdue", HistoryStatus.OVERDUE),
                new StatusOption("Returned", HistoryStatus.RETURNED),
                new StatusOption("Lost", HistoryStatus.LOST),
                new StatusOption("Reversed", HistoryStatus.REVERSED));
        status.getSelectionModel().selectFirst();

        sort.getItems().addAll(
                new SortOption("Newest first", HistorySort.NEWEST),
                new SortOption("Oldest first", HistorySort.OLDEST),
                new SortOption("Due date: earliest", HistorySort.DUE_EARLIEST),
                new SortOption("Due date: latest", HistorySort.DUE_LATEST),
                new SortOption("Student A to Z", HistorySort.STUDENT),
                new SortOption("Book A to Z", HistorySort.BOOK),
                new SortOption("Recently returned", HistorySort.RETURNED_LATEST));
        sort.getSelectionModel().selectFirst();

        from.setPromptText("From date");
        to.setPromptText("To date");
        studentFilter.setPromptText("Student ID or name");
        bookFilter.setPromptText("Book title, ISBN or copy code");

        debounce.setOnFinished(e -> filtersChanged());
        search.textProperty().addListener((obs, was, now) -> debounce.playFromStart());
        studentFilter.textProperty().addListener((obs, was, now) -> debounce.playFromStart());
        bookFilter.textProperty().addListener((obs, was, now) -> debounce.playFromStart());
        status.valueProperty().addListener((obs, was, now) -> filtersChanged());
        sort.valueProperty().addListener((obs, was, now) -> filtersChanged());
        from.valueProperty().addListener((obs, was, now) -> filtersChanged());
        to.valueProperty().addListener((obs, was, now) -> filtersChanged());
        clearButton.setOnAction(e -> clearFilters());

        detailsButton.setOnAction(e -> showDetails(selected()));
        exportButton.setOnAction(e -> exportCsv());
        reverseButton.getStyleClass().add("danger");
        reverseButton.setOnAction(e -> showReverseDialog(selected()));

        HBox.setHgrow(search, Priority.ALWAYS);
        HBox firstRow = new HBox(12, search, status, sort);
        status.setPrefWidth(160);
        sort.setPrefWidth(190);

        HBox.setHgrow(studentFilter, Priority.ALWAYS);
        HBox.setHgrow(bookFilter, Priority.ALWAYS);
        from.setPrefWidth(150);
        to.setPrefWidth(150);
        HBox secondRow = new HBox(12, from, to, studentFilter, bookFilter, clearButton);

        HBox actions = new HBox(10, detailsButton);
        if (canReverse) actions.getChildren().add(reverseButton);
        Label spacer = new Label();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        actions.getChildren().addAll(spacer, exportButton);

        VBox root = new VBox(14);
        if (!session.has(Permission.TRANSACTION_VIEW_ALL)) {
            Label scope = new Label("You can see the transactions you issued or took back.");
            scope.getStyleClass().add("muted");
            root.getChildren().add(scope);
        }
        VBox.setVgrow(table, Priority.ALWAYS);
        root.getChildren().addAll(firstRow, secondRow, actions, table, pager);
        updateButtons();
        load();
        return root;
    }

    // ------------------------------------------------------------------ loading

    private void filtersChanged() {
        if (resetting) return;
        pager.reset();
        load();
    }

    private void clearFilters() {
        resetting = true;
        search.getField().clear();
        studentFilter.clear();
        bookFilter.clear();
        from.setValue(null);
        to.setValue(null);
        status.getSelectionModel().selectFirst();
        sort.getSelectionModel().selectFirst();
        resetting = false;
        debounce.stop();
        filtersChanged();
    }

    private HistoryFilter currentFilter() {
        StatusOption s = status.getValue();
        SortOption o = sort.getValue();
        return new HistoryFilter(search.getField().getText(), studentFilter.getText(), bookFilter.getText(),
                s == null ? null : s.value(), from.getValue(), to.getValue(),
                o == null ? HistorySort.NEWEST : o.value());
    }

    private void load() {
        int token = ++loadToken;
        table.showLoading();
        HistoryFilter filter = currentFilter();
        int offset = pager.getOffset();

        Task<PageResult<HistoryEntry>> task = new Task<>() {
            @Override protected PageResult<HistoryEntry> call() {
                return service.history(session, filter, offset, PAGE_SIZE);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            PageResult<HistoryEntry> result = task.getValue();
            int before = pager.getPage();
            pager.setTotal(result.total());
            if (pager.getPage() != before) {
                load();
                return;
            }
            table.showItems(result.items());
            updateButtons();
        });
        task.setOnFailed(e -> {
            if (token != loadToken) return;
            log.warn("Could not load transaction history: {}", task.getException().toString());
            table.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-history");
    }

    private void updateButtons() {
        HistoryEntry e = selected();
        detailsButton.setDisable(e == null);
        reverseButton.setDisable(e == null || e.status() == LoanStatus.REVERSED);
    }

    private HistoryEntry selected() {
        return table.getTable().getSelectionModel().getSelectedItem();
    }

    // ------------------------------------------------------------------ details

    private void showDetails(HistoryEntry entry) {
        if (entry == null) return;
        Task<HistoryDetails> task = new Task<>() {
            @Override protected HistoryDetails call() {
                return service.details(session, entry.itemId());
            }
        };
        task.setOnSucceeded(e -> AppDialog.view(window(), "Transaction " + entry.transactionCode(),
                detailsContent(task.getValue()), 580));
        task.setOnFailed(e -> {
            log.warn("Could not load transaction details: {}", task.getException().toString());
            Toasts.error(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-history-details");
    }

    private static Node detailsContent(HistoryDetails d) {
        HistoryEntry e = d.entry();
        Label title = new Label(e.bookTitle());
        title.getStyleClass().add("section-title");
        title.setWrapText(true);
        Label badge = StatusBadge.of(statusText(e), statusKind(e.status()));
        HBox header = new HBox(12, title, badge);
        header.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(12);
        int i = 0;
        addInfo(grid, i++, "TRANSACTION", e.transactionCode());
        addInfo(grid, i++, "STUDENT", e.studentName() + " (" + e.studentNo() + ")");
        addInfo(grid, i++, "BOOK ID", e.bookCode());
        addInfo(grid, i++, "COPY", e.copyCode() + " (now " + copyStatusText(d.copyStatus()) + ")");
        addInfo(grid, i++, "ISSUE DATE", DisplayFormats.date(e.issueDate()));
        addInfo(grid, i++, "DUE DATE", DisplayFormats.date(e.dueDate()));
        addInfo(grid, i++, "RETURN DATE", e.returnDate() == null ? "Not returned" : DisplayFormats.date(e.returnDate()));
        addInfo(grid, i++, "CONDITION", e.condition() == null ? "Not returned"
                : TransactionService.conditionLabel(e.condition()));
        addInfo(grid, i++, e.status() == LoanStatus.OVERDUE ? "DAYS OVERDUE" : "DAYS LATE", String.valueOf(e.daysLate()));
        addInfo(grid, i++, "ISSUED BY", e.issuedBy());
        addInfo(grid, i++, "RETURNED BY", e.returnedBy() == null ? "Not returned" : e.returnedBy());
        addInfo(grid, i, "RETURN NOTES", e.notes() == null || e.notes().isBlank() ? "None" : e.notes());

        VBox box = new VBox(16, header, grid);
        if (!d.corrections().isEmpty()) {
            Label heading = new Label("Corrections");
            heading.getStyleClass().add("section-title");
            VBox list = new VBox(8);
            for (Correction c : d.corrections()) {
                Label line = new Label(c.action() + " by " + c.performedBy() + " on " + c.performedAt()
                        + "\nReason: " + c.reason());
                line.setWrapText(true);
                line.getStyleClass().add("info-value");
                list.getChildren().add(line);
            }
            box.getChildren().addAll(heading, list);
        }
        box.setPrefWidth(520);
        return box;
    }

    // ------------------------------------------------------------------ reversal

    private void showReverseDialog(HistoryEntry entry) {
        if (entry == null || !canReverse || entry.status() == LoanStatus.REVERSED) return;

        Label what = new Label(entry.bookTitle() + "\n" + entry.studentName() + " (" + entry.studentNo() + ")  |  "
                + entry.transactionCode() + "  |  " + TransactionService.statusLabel(entry.status()));
        what.getStyleClass().add("info-value");
        what.setWrapText(true);

        Label effect = new Label(effectText(entry)
                + " The original record stays in the history, marked Reversed, with your reason. This cannot be undone.");
        effect.getStyleClass().add("muted");
        effect.setWrapText(true);

        TextField reason = new TextField();
        reason.setPromptText("For example: issued to the wrong student");
        FormField reasonField = new FormField("Reason", reason);

        VBox content = new VBox(14, what, effect, reasonField);
        String[] captured = new String[1];
        boolean done = AppDialog.form(window(), "Reverse loan", "Use this only for a loan that was recorded by mistake.",
                content, "Reverse loan",
                () -> {
                    String text = reason.getText() == null ? "" : reason.getText().trim();
                    if (text.length() < 3) {
                        reasonField.setError("Give a reason (at least 3 characters).");
                        return false;
                    }
                    reasonField.clearError();
                    captured[0] = text;
                    return true;
                },
                () -> service.reverse(session, entry.itemId(), captured[0]), 520);

        if (done) {
            Toasts.success("Loan reversed: " + entry.bookTitle() + ".");
            load();
        }
    }

    private static String effectText(HistoryEntry e) {
        return switch (e.status()) {
            case ACTIVE, OVERDUE -> "The book is still out, so its copy becomes available for lending again.";
            default -> "The copy keeps its current status. If it needs changing, update it in Books.";
        };
    }

    // ------------------------------------------------------------------ export

    private void exportCsv() {
        HistoryFilter filter = currentFilter();
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Export transaction history");
        chooser.setInitialFileName("transaction-history-" + LocalDate.now() + ".csv");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV file (*.csv)", "*.csv"));
        File file = chooser.showSaveDialog(window());
        if (file == null) return;
        File target = file.getName().toLowerCase().endsWith(".csv") ? file : new File(file.getPath() + ".csv");

        exportButton.setDisable(true);
        Task<Integer> task = new Task<>() {
            @Override protected Integer call() {
                return service.exportCsv(session, filter, target.toPath());
            }
        };
        task.setOnSucceeded(e -> {
            exportButton.setDisable(false);
            Toasts.success("Exported " + task.getValue() + (task.getValue() == 1 ? " record to " : " records to ")
                    + target.getName() + ".");
        });
        task.setOnFailed(e -> {
            exportButton.setDisable(false);
            log.warn("History export failed: {}", task.getException().toString());
            AppDialog.message(window(), "Export failed", GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "export-history");
    }

    // ------------------------------------------------------------------ helpers

    private static String statusText(HistoryEntry e) {
        String label = TransactionService.statusLabel(e.status());
        return e.status() == LoanStatus.OVERDUE ? label + " " + e.daysLate() + (e.daysLate() == 1 ? " day" : " days") : label;
    }

    private static Kind statusKind(LoanStatus s) {
        return switch (s) {
            case ACTIVE -> Kind.INFO;
            case OVERDUE -> Kind.WARNING;
            case RETURNED -> Kind.SUCCESS;
            case LOST -> Kind.DANGER;
            case REVERSED -> Kind.NEUTRAL;
        };
    }

    private static String copyStatusText(String status) {
        return switch (status) {
            case "AVAILABLE" -> "Available";
            case "BORROWED" -> "Borrowed";
            case "DAMAGED" -> "Damaged";
            case "LOST" -> "Lost";
            case "MAINTENANCE" -> "In maintenance";
            default -> status;
        };
    }

    private static void addInfo(GridPane grid, int index, String label, String value) {
        Label l = new Label(label);
        l.getStyleClass().add("info-label");
        Label v = new Label(value);
        v.getStyleClass().add("info-value");
        v.setWrapText(true);
        grid.add(new VBox(2, l, v), index % 2, index / 2);
    }

    private Window window() {
        return table.getScene() == null ? null : table.getScene().getWindow();
    }

    private static void start(Task<?> task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
