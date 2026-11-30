package com.librarymanagement.controllers;

import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuditService;
import com.librarymanagement.services.AuditService.AuditCategory;
import com.librarymanagement.services.AuditService.AuditEntry;
import com.librarymanagement.services.AuditService.AuditFilter;
import com.librarymanagement.services.AuditService.AuditSort;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Pager;
import com.librarymanagement.ui.SearchField;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.utils.GlobalExceptionHandler;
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
 * Audit Logs: a read-only, searchable record of who did what and when (administrators only; the service checks).
 * There is deliberately no way to edit or delete an entry. Entries can be exported to CSV.
 */
public final class AuditLogPage {

    private static final Logger log = LoggerFactory.getLogger(AuditLogPage.class);
    private static final int PAGE_SIZE = 25;

    private record CategoryOption(String label, AuditCategory value) {
        @Override public String toString() { return label; }
    }

    private record SortOption(String label, AuditSort value) {
        @Override public String toString() { return label; }
    }

    private final Session session;
    private final AuditService service;

    private final DataTable<AuditEntry> table = new DataTable<>();
    private final SearchField search = new SearchField("Search action, record, details or user");
    private final ComboBox<CategoryOption> category = new ComboBox<>();
    private final ComboBox<SortOption> sort = new ComboBox<>();
    private final DatePicker from = new DatePicker();
    private final DatePicker to = new DatePicker();
    private final TextField userFilter = new TextField();
    private final Button clearButton = new Button("Clear filters", Icon.CLOSE.view(14));
    private final Button detailsButton = new Button("View details", Icon.EYE.view(16));
    private final Button exportButton = new Button("Export CSV", Icon.BACKUP.view(16));
    private final Pager pager = new Pager(PAGE_SIZE, page -> load());
    private final PauseTransition debounce = new PauseTransition(Duration.millis(300));
    private boolean resetting;
    private int loadToken;

    private AuditLogPage(Session session, AuditService service) {
        this.session = session;
        this.service = service;
    }

    public static Node build(Session session, AuditService service) {
        return new AuditLogPage(session, service).create();
    }

    private Node create() {
        table.addTextColumn("Time", e -> DisplayFormats.dateTime(e.timeUtc()));
        table.addTextColumn("User", AuditEntry::userName);
        table.addTextColumn("Action", AuditEntry::action);
        table.addTextColumn("Category", AuditEntry::category);
        table.addTextColumn("Record", AuditLogPage::recordText);
        table.addTextColumn("Details", e -> oneLine(e.details()));
        table.setEmptyState(Icon.SHIELD, "No audit entries found",
                "Activity is recorded here as people use the system. Try clearing the filters if you expected results.");
        table.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateButtons());
        table.getTable().setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) showDetails(selected());
        });

        category.getItems().add(new CategoryOption("All categories", null));
        for (AuditCategory c : AuditCategory.values()) {
            if (c != AuditCategory.OTHER) category.getItems().add(new CategoryOption(c.label(), c));
        }
        category.getSelectionModel().selectFirst();

        sort.getItems().addAll(
                new SortOption("Newest first", AuditSort.NEWEST),
                new SortOption("Oldest first", AuditSort.OLDEST),
                new SortOption("User A to Z", AuditSort.USER),
                new SortOption("Action A to Z", AuditSort.ACTION));
        sort.getSelectionModel().selectFirst();

        from.setPromptText("From date");
        to.setPromptText("To date");
        userFilter.setPromptText("User name or username");

        debounce.setOnFinished(e -> filtersChanged());
        search.textProperty().addListener((obs, was, now) -> debounce.playFromStart());
        userFilter.textProperty().addListener((obs, was, now) -> debounce.playFromStart());
        category.valueProperty().addListener((obs, was, now) -> filtersChanged());
        sort.valueProperty().addListener((obs, was, now) -> filtersChanged());
        from.valueProperty().addListener((obs, was, now) -> filtersChanged());
        to.valueProperty().addListener((obs, was, now) -> filtersChanged());
        clearButton.setOnAction(e -> clearFilters());

        detailsButton.setOnAction(e -> showDetails(selected()));
        exportButton.setOnAction(e -> exportCsv());

        HBox.setHgrow(search, Priority.ALWAYS);
        category.setPrefWidth(220);
        sort.setPrefWidth(170);
        HBox firstRow = new HBox(12, search, category, sort);

        HBox.setHgrow(userFilter, Priority.ALWAYS);
        from.setPrefWidth(150);
        to.setPrefWidth(150);
        HBox secondRow = new HBox(12, from, to, userFilter, clearButton);

        Label spacer = new Label();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox actions = new HBox(10, detailsButton, spacer, exportButton);

        Label note = new Label("The audit log is a permanent record. Entries cannot be edited or deleted.");
        note.getStyleClass().add("muted");

        VBox root = new VBox(14);
        VBox.setVgrow(table, Priority.ALWAYS);
        root.getChildren().addAll(note, firstRow, secondRow, actions, table, pager);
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
        userFilter.clear();
        from.setValue(null);
        to.setValue(null);
        category.getSelectionModel().selectFirst();
        sort.getSelectionModel().selectFirst();
        resetting = false;
        debounce.stop();
        filtersChanged();
    }

    private AuditFilter currentFilter() {
        CategoryOption c = category.getValue();
        SortOption o = sort.getValue();
        return new AuditFilter(search.getField().getText(), userFilter.getText(), c == null ? null : c.value(),
                from.getValue(), to.getValue(), o == null ? AuditSort.NEWEST : o.value());
    }

    private void load() {
        int token = ++loadToken;
        table.showLoading();
        AuditFilter filter = currentFilter();
        int offset = pager.getOffset();

        Task<PageResult<AuditEntry>> task = new Task<>() {
            @Override protected PageResult<AuditEntry> call() {
                return service.list(session, filter, offset, PAGE_SIZE);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            PageResult<AuditEntry> result = task.getValue();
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
            log.warn("Could not load the audit log: {}", task.getException().toString());
            table.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-audit");
    }

    private void updateButtons() {
        detailsButton.setDisable(selected() == null);
    }

    private AuditEntry selected() {
        return table.getTable().getSelectionModel().getSelectedItem();
    }

    // ------------------------------------------------------------------ details

    private void showDetails(AuditEntry e) {
        if (e == null) return;
        Label title = new Label(e.action());
        title.getStyleClass().add("section-title");
        title.setWrapText(true);

        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(12);
        int i = 0;
        addInfo(grid, i++, "TIME", DisplayFormats.dateTime(e.timeUtc()));
        addInfo(grid, i++, "USER", e.username() == null ? e.userName() : e.userName() + " (" + e.username() + ")");
        addInfo(grid, i++, "CATEGORY", e.category());
        addInfo(grid, i++, "ACTION CODE", e.actionCode());
        addInfo(grid, i++, "RECORD", recordText(e).isEmpty() ? "None" : recordText(e));
        addInfo(grid, i, "ENTRY NUMBER", String.valueOf(e.id()));

        VBox box = new VBox(16, title, grid);
        box.getChildren().add(block("Details", e.details()));
        if (notBlank(e.oldValue()) || notBlank(e.newValue())) {
            box.getChildren().add(block("Before", e.oldValue()));
            box.getChildren().add(block("After", e.newValue()));
        }
        box.setPrefWidth(540);
        AppDialog.view(window(), "Audit entry " + e.id(), box, 600);
    }

    private static Node block(String heading, String text) {
        Label h = new Label(heading.toUpperCase());
        h.getStyleClass().add("info-label");
        Label v = new Label(notBlank(text) ? text : "None");
        v.getStyleClass().add("info-value");
        v.setWrapText(true);
        v.setMaxWidth(Double.MAX_VALUE);
        return new VBox(2, h, v);
    }

    // ------------------------------------------------------------------ export

    private void exportCsv() {
        AuditFilter filter = currentFilter();
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Export audit log");
        chooser.setInitialFileName("audit-log-" + LocalDate.now() + ".csv");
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
            Toasts.success("Exported " + task.getValue() + (task.getValue() == 1 ? " entry to " : " entries to ")
                    + target.getName() + ".");
            load(); // the export is itself an entry
        });
        task.setOnFailed(e -> {
            exportButton.setDisable(false);
            log.warn("Audit export failed: {}", task.getException().toString());
            AppDialog.message(window(), "Export failed", GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "export-audit");
    }

    // ------------------------------------------------------------------ helpers

    private static String recordText(AuditEntry e) {
        if (e.entityType() == null) return "";
        return notBlank(e.entityId()) ? e.entityType() + " " + e.entityId() : e.entityType();
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static void addInfo(GridPane grid, int index, String label, String value) {
        Label l = new Label(label);
        l.getStyleClass().add("info-label");
        Label v = new Label(value == null ? "" : value);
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
