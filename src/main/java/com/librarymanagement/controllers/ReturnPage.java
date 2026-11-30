package com.librarymanagement.controllers;

import com.librarymanagement.security.Session;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.CirculationService.ActiveLoan;
import com.librarymanagement.services.CirculationService.RenewalReceipt;
import com.librarymanagement.services.CirculationService.ReturnCondition;
import com.librarymanagement.services.CirculationService.ReturnReceipt;
import com.librarymanagement.services.CirculationService.ReturnRequest;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.BadgeColumn;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.FormField;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Pager;
import com.librarymanagement.ui.SearchField;
import com.librarymanagement.ui.StatusBadge.Kind;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.GlobalExceptionHandler;
import com.librarymanagement.utils.DisplayFormats;
import javafx.animation.PauseTransition;
import javafx.concurrent.Task;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DateCell;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import javafx.util.Duration;
import javafx.util.StringConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/** Return Book: the list of loans not yet returned, and a dialog that records one return with its condition. */
public final class ReturnPage {

    private static final Logger log = LoggerFactory.getLogger(ReturnPage.class);
    private static final int PAGE_SIZE = 20;

    private final Session session;
    private final CirculationService service;

    private final DataTable<ActiveLoan> table = new DataTable<>();
    private final SearchField search = new SearchField("Search by student ID, name, book title or copy code");
    private final CheckBox overdueOnly = new CheckBox("Overdue only");
    private final Pager pager = new Pager(PAGE_SIZE, page -> load());
    private final Button returnButton = new Button("Return selected book", Icon.RETURN.view(16));
    private final Button renewButton = new Button("Renew loan", Icon.HISTORY.view(16));
    private final PauseTransition debounce = new PauseTransition(Duration.millis(300));
    private int loadToken;

    private ReturnPage(Session session, CirculationService service) {
        this.session = session;
        this.service = service;
    }

    public static Node build(Session session, CirculationService service) {
        return new ReturnPage(session, service).create();
    }

    private Node create() {
        table.addTextColumn("Student ID", ActiveLoan::studentNo);
        table.addTextColumn("Student", ActiveLoan::studentName);
        table.addTextColumn("Book", ActiveLoan::bookTitle);
        table.addTextColumn("Copy", ActiveLoan::copyCode);
        table.addTextColumn("Issued", l -> DisplayFormats.date(l.issueDate()));
        table.addTextColumn("Due", l -> DisplayFormats.date(l.dueDate()));
        table.addColumn(BadgeColumn.of("Status", ReturnPage::statusText, l -> l.overdue() ? Kind.DANGER : Kind.INFO));
        table.setEmptyState(Icon.RETURN, "No loans to return", "Books that are on loan appear here.");
        table.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateButtons());
        table.getTable().setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) showReturnDialog(selected());
        });

        returnButton.getStyleClass().add("primary");
        returnButton.setOnAction(e -> showReturnDialog(selected()));
        overdueOnly.selectedProperty().addListener((obs, was, now) -> filtersChanged());
        debounce.setOnFinished(e -> filtersChanged());
        search.textProperty().addListener((obs, was, now) -> debounce.playFromStart());

        HBox.setHgrow(search, Priority.ALWAYS);
        HBox toolbar = new HBox(12, search, overdueOnly);
        renewButton.setOnAction(e -> renew(selected()));
        HBox actions = new HBox(10, returnButton, renewButton);

        VBox.setVgrow(table, Priority.ALWAYS);
        VBox root = new VBox(14, toolbar, actions, table, pager);
        updateButtons();
        load();
        return root;
    }

    private void filtersChanged() {
        pager.reset();
        load();
    }

    private void load() {
        int token = ++loadToken;
        table.showLoading();
        String term = search.getField().getText();
        boolean overdue = overdueOnly.isSelected();
        int offset = pager.getOffset();

        Task<PageResult<ActiveLoan>> task = new Task<>() {
            @Override protected PageResult<ActiveLoan> call() {
                return service.activeLoans(session, term, overdue, offset, PAGE_SIZE);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            PageResult<ActiveLoan> result = task.getValue();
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
            log.error("Could not load active loans", task.getException());
            table.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-active-loans");
    }

    private void updateButtons() {
        ActiveLoan loan = selected();
        returnButton.setDisable(loan == null);
        // Disabled with the reason as a tooltip: renewals off, overdue, limit reached, inactive student.
        renewButton.setDisable(loan == null || !loan.canRenew());
        renewButton.setTooltip(loan == null || loan.canRenew() ? null : new Tooltip(loan.renewalBlocker()));
    }

    private ActiveLoan selected() {
        return table.getTable().getSelectionModel().getSelectedItem();
    }

    // ------------------------------------------------------------------ return dialog

    private void showReturnDialog(ActiveLoan loan) {
        if (loan == null) return;

        GridPane info = new GridPane();
        info.setHgap(32);
        info.setVgap(8);
        addInfo(info, 0, "STUDENT", loan.studentName() + " (" + loan.studentNo() + ")");
        addInfo(info, 1, "BOOK", loan.bookTitle());
        addInfo(info, 2, "COPY", loan.copyCode());
        addInfo(info, 3, "DUE", DisplayFormats.date(loan.dueDate()));

        ComboBox<ReturnCondition> condition = new ComboBox<>();
        condition.getItems().addAll(ReturnCondition.values());
        condition.setValue(ReturnCondition.GOOD);
        condition.setMaxWidth(Double.MAX_VALUE);
        condition.setConverter(new StringConverter<>() {
            @Override public String toString(ReturnCondition c) { return c == null ? "" : conditionLabel(c); }
            @Override public ReturnCondition fromString(String s) { return null; }
        });
        FormField conditionField = new FormField("Condition of the book", condition);

        LocalDate today = LocalDate.now();
        LocalDate issued = LocalDate.parse(loan.issueDate());
        DatePicker returnDate = new DatePicker(today);
        returnDate.setEditable(false);
        returnDate.setMaxWidth(Double.MAX_VALUE);
        returnDate.setDayCellFactory(picker -> new DateCell() {
            @Override public void updateItem(LocalDate date, boolean empty) {
                super.updateItem(date, empty);
                if (!empty && (date.isAfter(today) || date.isBefore(issued))) setDisable(true);
            }
        });
        FormField dateField = new FormField("Return date", returnDate);

        TextField notes = new TextField();
        FormField notesField = new FormField("Notes", notes);

        Label effect = new Label();
        effect.getStyleClass().add("muted");
        effect.setWrapText(true);
        Runnable refreshEffect = () -> {
            ReturnCondition c = condition.getValue();
            effect.setText(effectText(c));
            notes.setPromptText(c == ReturnCondition.GOOD ? "Optional" : "Required: describe what happened");
        };
        condition.valueProperty().addListener((obs, was, now) -> refreshEffect.run());
        refreshEffect.run();

        VBox content = new VBox(14, info);
        if (loan.overdue()) {
            Label late = new Label("This book is " + loan.daysOverdue() + (loan.daysOverdue() == 1 ? " day" : " days")
                    + " overdue. There are no fines; the return is simply recorded.");
            late.getStyleClass().add("muted");
            late.setWrapText(true);
            content.getChildren().add(late);
        }
        content.getChildren().addAll(conditionField, dateField, notesField, effect);

        ReturnRequest[] request = new ReturnRequest[1];
        ReturnReceipt[] receipt = new ReturnReceipt[1];
        boolean done = AppDialog.form(window(), "Return book", loan.bookTitle(), content, "Record return",
                () -> {
                    ReturnCondition c = condition.getValue();
                    LocalDate date = returnDate.getValue();
                    boolean ok = true;
                    if (c == null) {
                        conditionField.setError("Choose the condition.");
                        ok = false;
                    } else {
                        conditionField.clearError();
                    }
                    if (date == null) {
                        dateField.setError("Choose the return date.");
                        ok = false;
                    } else {
                        dateField.clearError();
                    }
                    String text = notes.getText() == null ? "" : notes.getText().trim();
                    if (c != null && c != ReturnCondition.GOOD && text.length() < 3) {
                        notesField.setError(c == ReturnCondition.LOST ? "Add a short note about the lost book."
                                : "Add a short note describing the damage.");
                        ok = false;
                    } else {
                        notesField.clearError();
                    }
                    if (ok) request[0] = new ReturnRequest(loan.itemId(), c, date, text);
                    return ok;
                },
                () -> receipt[0] = service.returnLoan(session, request[0]), 520);

        if (done && receipt[0] != null) {
            Toasts.success(successMessage(receipt[0]));
            load();
        }
    }

    // ------------------------------------------------------------------ renewal

    private void renew(ActiveLoan loan) {
        if (loan == null || !loan.canRenew()) return;
        boolean confirmed = AppDialog.confirm(window(), "Renew this loan?",
                loan.bookTitle() + " (" + loan.studentName() + ") will get a later due date. Current due date: "
                        + DisplayFormats.date(loan.dueDate()) + ". Renewals used so far: " + loan.renewals() + ".",
                "Renew", false);
        if (!confirmed) return;

        Task<RenewalReceipt> task = new Task<>() {
            @Override protected RenewalReceipt call() {
                return service.renew(session, loan.itemId());
            }
        };
        task.setOnSucceeded(e -> {
            RenewalReceipt r = task.getValue();
            Toasts.success("Renewed. New due date: " + DisplayFormats.date(r.newDueDate()) + " (renewal "
                    + r.renewalsUsed() + " of " + r.renewalsAllowed() + ").");
            load();
        });
        task.setOnFailed(e -> {
            log.warn("Renewal failed: {}", task.getException().toString());
            Toasts.error(GlobalExceptionHandler.userMessage(task.getException()));
            load();
        });
        start(task, "renew-loan");
    }

    // ------------------------------------------------------------------ helpers

    private static String statusText(ActiveLoan l) {
        if (!l.overdue()) return "On loan";
        return "Overdue " + l.daysOverdue() + (l.daysOverdue() == 1 ? " day" : " days");
    }

    static String conditionLabel(ReturnCondition c) {
        return switch (c) {
            case GOOD -> "Good";
            case MINOR_DAMAGE -> "Minor damage";
            case DAMAGED -> "Damaged";
            case LOST -> "Lost";
        };
    }

    private static String effectText(ReturnCondition c) {
        if (c == null) return "";
        return switch (c) {
            case GOOD -> "The copy becomes available for lending again.";
            case MINOR_DAMAGE -> "The copy becomes available again. Describe the damage in the notes.";
            case DAMAGED -> "The copy will not be available for lending until it is checked or repaired.";
            case LOST -> "The loan is closed and the copy is marked Lost.";
        };
    }

    private static String successMessage(ReturnReceipt r) {
        String late = r.daysLate() > 0 ? " It was " + r.daysLate() + (r.daysLate() == 1 ? " day" : " days") + " late." : "";
        return switch (r.condition()) {
            case GOOD, MINOR_DAMAGE -> "Return recorded: " + r.bookTitle() + "." + late;
            case DAMAGED -> "Return recorded. The copy is not available until it is checked." + late;
            case LOST -> "Recorded as lost: " + r.bookTitle() + "." + late;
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
