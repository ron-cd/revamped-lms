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
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.util.StringConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.function.Consumer;

/**
 * System Settings (administrators): library details, borrowing rules, student ID format, sign-in and session rules,
 * the date and time format, notification preferences, automatic backups and the report folder. Validation and saving happen in {@link SettingsService}; this screen only collects values.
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
    private final CheckBox notifyDueSoon = new CheckBox("Books that are due soon");
    private final TextField dueSoonDays = numberField();
    private final CheckBox notifyOverdue = new CheckBox("Books that are overdue");
    private final CheckBox notifyLoanEvents = new CheckBox("Each time books are issued or returned");
    private final CheckBox notifyBackup = new CheckBox("Backup completed or failed");
    private final CheckBox notifyAdminEvents = new CheckBox(
            "Administrative events (locked accounts, role changes, reversed loans)");

    private final CheckBox autoBackup = new CheckBox("Back up automatically while the application is open");
    private final ComboBox<String> backupSchedule = new ComboBox<>();
    private final TextField backupRetention = numberField();
    private final TextField backupDirectory = new TextField();
    private final TextField reportDirectory = new TextField();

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

        VBox notifications = section("Notifications", "Which notifications are created. They appear under the bell.",
                notifyDueSoon,
                grid(new FormField("Look this many days ahead for \"due soon\"", dueSoonDays)),
                notifyOverdue,
                notifyLoanEvents,
                notifyBackup,
                notifyAdminEvents,
                hint("Due soon and overdue are each one summary that is updated, not one message per book. "
                        + "System warnings are always shown. Changes apply the next time notifications are checked."));

        backupSchedule.getItems().addAll(SettingsService.BACKUP_SCHEDULES);
        backupSchedule.setConverter(scheduleConverter());
        backupDirectory.setPromptText("Default folder inside the application data");
        Button browse = new Button("Browse...");
        browse.setOnAction(e -> chooseFolder(shell, backupDirectory, "Choose the backup folder"));
        Button useDefault = new Button("Use default");
        useDefault.setOnAction(e -> backupDirectory.clear());
        HBox folderRow = new HBox(8, backupDirectory, browse, useDefault);
        HBox.setHgrow(backupDirectory, Priority.ALWAYS);

        reportDirectory.setPromptText("Default folder inside the application data");
        Button browseReports = new Button("Browse...");
        browseReports.setOnAction(e -> chooseFolder(shell, reportDirectory, "Choose the report folder"));
        Button useDefaultReports = new Button("Use default");
        useDefaultReports.setOnAction(e -> reportDirectory.clear());
        HBox reportFolderRow = new HBox(8, reportDirectory, browseReports, useDefaultReports);
        HBox.setHgrow(reportDirectory, Priority.ALWAYS);

        VBox backups = section("Backups", "Where backups are saved and when they are made automatically.",
                autoBackup,
                grid(new FormField("How often", backupSchedule),
                        new FormField("Automatic backups to keep", backupRetention)),
                new VBox(6, labelled("Backup folder"), folderRow),
                hint("Automatic backups are made when the application starts and while it is open, if one is due. "
                        + "Only automatic backups are removed to keep the number above; manual backups are never "
                        + "deleted by the application. A folder on another drive or a USB disk protects you if "
                        + "this computer's disk fails. Back up now and Restore are on the Backup and Restore page."));

        VBox reportsSection = section("Reports", "Where the save dialog starts when you save a report.",
                new VBox(6, labelled("Report folder"), reportFolderRow),
                hint("Reports are created from the Reports and Analytics page and saved as PDF or CSV. You can still "
                        + "choose another folder each time you save."));

        VBox body = new VBox(16, problems, library, borrowing, students, security, display, notifications, backups,
                reportsSection);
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
        notifyDueSoon.setSelected(s.notifyDueSoon());
        dueSoonDays.setText(String.valueOf(s.dueSoonDays()));
        notifyOverdue.setSelected(s.notifyOverdue());
        notifyLoanEvents.setSelected(s.notifyLoanEvents());
        notifyBackup.setSelected(s.notifyBackup());
        notifyAdminEvents.setSelected(s.notifyAdminEvents());
        autoBackup.setSelected(s.autoBackup());
        backupSchedule.setValue(s.backupSchedule());
        backupRetention.setText(String.valueOf(s.backupRetention()));
        backupDirectory.setText(s.backupDirectory());
        reportDirectory.setText(s.reportDirectory());
    }

    private static void chooseFolder(AppShell shell, TextField field, String title) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(title);
        File current = field.getText() == null || field.getText().isBlank() ? null : new File(field.getText().trim());
        if (current != null && current.isDirectory()) chooser.setInitialDirectory(current);
        File chosen = chooser.showDialog(shell.getScene() == null ? null : shell.getScene().getWindow());
        if (chosen != null) field.setText(chosen.getAbsolutePath());
    }

    /** Reads the controls (UI thread). An empty or unreadable number becomes -1 so the service reports the range. */
    private Settings collect() {
        return new Settings(libraryName.getText(), libraryInfo.getText(),
                number(maxActive), number(defaultDays), number(maxDays),
                renewals.isSelected(), number(maxRenewals), blockOverdue.isSelected(), damagedToMaintenance.isSelected(),
                studentIdFormat.getText(), number(sessionTimeout), number(maxAttempts), number(lockoutMinutes),
                dateFormat.getValue() == null ? "" : dateFormat.getValue(),
                timeFormat.getValue() == null ? "" : timeFormat.getValue(),
                notifyDueSoon.isSelected(), number(dueSoonDays), notifyOverdue.isSelected(),
                notifyLoanEvents.isSelected(), notifyBackup.isSelected(), notifyAdminEvents.isSelected(),
                autoBackup.isSelected(), backupSchedule.getValue() == null ? "" : backupSchedule.getValue(),
                number(backupRetention), backupDirectory.getText() == null ? "" : backupDirectory.getText(),
                reportDirectory.getText() == null ? "" : reportDirectory.getText());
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

    private static Label labelled(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("field-label");
        return l;
    }

    private static StringConverter<String> scheduleConverter() {
        return new StringConverter<>() {
            @Override public String toString(String code) {
                return "WEEKLY".equals(code) ? "Once a week" : "DAILY".equals(code) ? "Once a day" : "";
            }
            @Override public String fromString(String s) { return null; }
        };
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
