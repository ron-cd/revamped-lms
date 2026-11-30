package com.librarymanagement.controllers;

import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.SettingsService.Settings;
import com.librarymanagement.ui.FormField;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.utils.GlobalExceptionHandler;
import com.librarymanagement.validation.ValidationException;
import javafx.concurrent.Task;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TextFormatter;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;

/**
 * System Settings (administrators): library details, borrowing rules, student ID format, sign-in and session rules and
 * the date and time format. Validation and saving happen in {@link SettingsService}; this screen only collects values.
 */
public final class SettingsPage {

    private static final Logger log = LoggerFactory.getLogger(SettingsPage.class);

    private final Session session;
    private final SettingsService service;
    private final Consumer<String> onLibraryNameChanged;

    private final TextField libraryName = new TextField();
    private final TextArea libraryInfo = new TextArea();
    private final TextField maxActive = numberField();
    private final TextField defaultDays = numberField();
    private final TextField maxDays = numberField();
    private final CheckBox renewals = new CheckBox("Allow students to renew a loan");
    private final TextField maxRenewals = numberField();
    private final CheckBox blockOverdue = new CheckBox("Students with overdue books cannot borrow more until they return them");
    private final CheckBox damagedToMaintenance = new CheckBox("Damaged returns go to \"Under maintenance\" for inspection");
    private final TextField studentIdFormat = new TextField();
    private final TextField sessionTimeout = numberField();
    private final TextField maxAttempts = numberField();
    private final TextField lockoutMinutes = numberField();
    private final ComboBox<String> dateFormat = new ComboBox<>();
    private final ComboBox<String> timeFormat = new ComboBox<>();

    private final Label problems = new Label();
    private final Button save = new Button("Save settings", Icon.CHECK.view(16));
    private final Button discard = new Button("Discard changes");

    private SettingsPage(Session session, SettingsService service, Consumer<String> onLibraryNameChanged) {
        this.session = session;
        this.service = service;
        this.onLibraryNameChanged = onLibraryNameChanged;
    }

    /** @param onLibraryNameChanged called with the new library name after a successful save */
    public static Node build(AppShell shell, Session session, SettingsService service,
                             Consumer<String> onLibraryNameChanged) {
        return new SettingsPage(session, service, onLibraryNameChanged).create(shell);
    }

    private Node create(AppShell shell) {
        save.getStyleClass().add("primary");
        save.setOnAction(e -> save());
        discard.setOnAction(e -> load());
        shell.setActions(discard, save);

        libraryInfo.setPrefRowCount(3);
        libraryInfo.setWrapText(true);
        studentIdFormat.setPromptText("{YEAR}-{SEQ:5}");
        dateFormat.getItems().addAll(DisplayFormats.DATE_PATTERNS);
        dateFormat.setConverter(exampleConverter());
        timeFormat.getItems().addAll(DisplayFormats.TIME_PATTERNS);
        timeFormat.setConverter(exampleConverter());

        problems.getStyleClass().add("error");
        problems.setWrapText(true);
        problems.setManaged(false);
        problems.setVisible(false);

        VBox library = section("Library", "Shown in the sidebar.",
                new FormField("Library name", libraryName).required(),
                new FormField("About the library (optional)", libraryInfo));

        VBox borrowing = section("Borrowing rules", "Used every time a book is issued, returned or renewed.",
                grid(new FormField("Maximum books per student", maxActive),
                        new FormField("Default borrowing period (days)", defaultDays),
                        new FormField("Longest borrowing period (days)", maxDays)),
                renewals,
                grid(new FormField("Maximum renewals per loan", maxRenewals)),
                blockOverdue,
                damagedToMaintenance,
                hint("A renewal adds the default borrowing period to the due date, never beyond the longest period. "
                        + "Overdue loans cannot be renewed. There are no fines."));

        VBox students = section("Student IDs", "How new student IDs are numbered. Existing IDs never change.",
                new FormField("Student ID format", studentIdFormat),
                hint("Use {YEAR} (2026), {YY} (26) and exactly one {SEQ:n} running number with n digits, "
                        + "for example {YEAR}-{SEQ:5} gives 2026-00001."));

        VBox security = section("Sign-in and sessions", "Apply to every account.",
                grid(new FormField("Session timeout (minutes)", sessionTimeout),
                        new FormField("Failed attempts before lockout", maxAttempts),
                        new FormField("Lockout duration (minutes)", lockoutMinutes)),
                hint("A new session timeout applies the next time someone signs in."));

        VBox display = section("Display", "How dates and times are shown. Stored data is not changed.",
                grid(new FormField("Date format", dateFormat), new FormField("Time format", timeFormat)));

        VBox body = new VBox(16, problems, library, borrowing, students, security, display);
        body.setMaxWidth(860);
        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        load();
        return scroll;
    }

    // ------------------------------------------------------------------ load and save

    private void load() {
        hideProblems();
        setDisabled(true);
        Task<Settings> task = new Task<>() {
            @Override protected Settings call() {
                return service.load(session);
            }
        };
        task.setOnSucceeded(e -> {
            fill(task.getValue());
            setDisabled(false);
        });
        task.setOnFailed(e -> {
            log.error("Could not load settings", task.getException());
            showProblems(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-settings");
    }

    private void save() {
        hideProblems();
        Settings values = collect();
        setDisabled(true);
        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                service.save(session, values);
                return null;
            }
        };
        task.setOnSucceeded(e -> {
            Toasts.success("Settings saved.");
            onLibraryNameChanged.accept(values.libraryName().trim().replaceAll("\\s+", " "));
            load();
        });
        task.setOnFailed(e -> {
            setDisabled(false);
            Throwable t = task.getException();
            if (t instanceof ValidationException ve) {
                showProblems(String.join("\n", ve.problems()));
            } else {
                log.warn("Saving settings failed: {}", t.toString());
                showProblems(GlobalExceptionHandler.userMessage(t));
            }
        });
        start(task, "save-settings");
    }

    private void fill(Settings s) {
        libraryName.setText(s.libraryName());
        libraryInfo.setText(s.libraryInfo());
        maxActive.setText(String.valueOf(s.maxActiveLoans()));
        defaultDays.setText(String.valueOf(s.defaultLoanDays()));
        maxDays.setText(String.valueOf(s.maxLoanDays()));
        renewals.setSelected(s.renewalsEnabled());
        maxRenewals.setText(String.valueOf(s.maxRenewals()));
        blockOverdue.setSelected(s.blockWhenOverdue());
        damagedToMaintenance.setSelected(s.damagedToMaintenance());
        studentIdFormat.setText(s.studentIdFormat());
        sessionTimeout.setText(String.valueOf(s.sessionTimeoutMinutes()));
        maxAttempts.setText(String.valueOf(s.maxLoginAttempts()));
        lockoutMinutes.setText(String.valueOf(s.lockoutMinutes()));
        dateFormat.setValue(s.dateFormat());
        timeFormat.setValue(s.timeFormat());
    }

    /** Reads the controls (UI thread). An empty or unreadable number becomes -1 so the service reports the range. */
    private Settings collect() {
        return new Settings(libraryName.getText(), libraryInfo.getText(),
                number(maxActive), number(defaultDays), number(maxDays),
                renewals.isSelected(), number(maxRenewals), blockOverdue.isSelected(), damagedToMaintenance.isSelected(),
                studentIdFormat.getText(), number(sessionTimeout), number(maxAttempts), number(lockoutMinutes),
                dateFormat.getValue() == null ? "" : dateFormat.getValue(),
                timeFormat.getValue() == null ? "" : timeFormat.getValue());
    }

    private void setDisabled(boolean disabled) {
        save.setDisable(disabled);
        discard.setDisable(disabled);
    }

    private void showProblems(String text) {
        problems.setText(text);
        problems.setManaged(true);
        problems.setVisible(true);
        setDisabled(false);
    }

    private void hideProblems() {
        problems.setText("");
        problems.setManaged(false);
        problems.setVisible(false);
    }

    // ------------------------------------------------------------------ building blocks

    private static VBox section(String title, String subtitle, Node... content) {
        Label heading = new Label(title);
        heading.getStyleClass().add("section-title");
        Label sub = new Label(subtitle);
        sub.getStyleClass().add("muted");
        sub.setWrapText(true);
        VBox box = new VBox(12, heading, sub);
        box.getChildren().addAll(content);
        box.getStyleClass().addAll("card", "card-tight");
        return box;
    }

    /** Fields side by side, three per row. */
    private static GridPane grid(FormField... fields) {
        GridPane grid = new GridPane();
        grid.setHgap(16);
        grid.setVgap(12);
        for (int i = 0; i < 3; i++) {
            ColumnConstraints col = new ColumnConstraints();
            col.setPercentWidth(100.0 / 3);
            col.setHgrow(Priority.ALWAYS);
            grid.getColumnConstraints().add(col);
        }
        for (int i = 0; i < fields.length; i++) grid.add(fields[i], i % 3, i / 3);
        return grid;
    }

    private static Label hint(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("muted");
        l.setWrapText(true);
        return l;
    }

    /** A text field that only accepts digits. */
    private static TextField numberField() {
        TextField field = new TextField();
        field.setTextFormatter(new TextFormatter<String>(change ->
                change.getControlNewText().matches("\\d{0,4}") ? change : null));
        return field;
    }

    private static int number(TextField field) {
        String text = field.getText() == null ? "" : field.getText().trim();
        if (text.isEmpty()) return -1;
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static StringConverter<String> exampleConverter() {
        return new StringConverter<>() {
            @Override public String toString(String pattern) {
                return pattern == null ? "" : DisplayFormats.example(pattern);
            }
            @Override public String fromString(String s) { return null; }
        };
    }

    private static void start(Task<?> task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
