package com.librarymanagement.controllers;

import com.librarymanagement.database.repositories.BackupRepository.Inspection;
import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.BackupService;
import com.librarymanagement.services.BackupService.BackupInfo;
import com.librarymanagement.services.BackupService.BackupKind;
import com.librarymanagement.services.BackupService.RestoreResult;
import com.librarymanagement.services.BackupService.Status;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.BadgeColumn;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Pager;
import com.librarymanagement.ui.StatusBadge.Kind;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.DisplayFormats;
import com.librarymanagement.utils.GlobalExceptionHandler;
import javafx.concurrent.Task;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * Backup and Restore (administrators): save a backup now, see the backups in the backup folder, check one, and
 * restore one. Every rule lives in {@link BackupService}; this screen only asks and shows the answer.
 */
public final class BackupPage {

    private static final Logger log = LoggerFactory.getLogger(BackupPage.class);
    private static final int PAGE_SIZE = 15;

    private final AppShell shell;
    private final Session session;
    private final BackupService service;
    private final Consumer<RestoreResult> onRestored;

    private final DataTable<BackupInfo> table = new DataTable<>();
    private final Pager pager = new Pager(PAGE_SIZE, page -> loadList());
    private final Label folder = new Label();
    private final Label latest = new Label();
    private final Label automatic = new Label();
    private final Label problem = new Label();
    private final Button backupNow = new Button("Back up now", Icon.BACKUP.view(16));
    private final Button verify = new Button("Check selected", Icon.CHECK.view(16));
    private final Button restoreSelected = new Button("Restore selected...");
    private final Button restoreOther = new Button("Restore from another file...");
    private int loadToken;
    private boolean busy;

    private BackupPage(AppShell shell, Session session, BackupService service, Consumer<RestoreResult> onRestored) {
        this.shell = shell;
        this.session = session;
        this.service = service;
        this.onRestored = onRestored;
    }

    /** @param onRestored called after a successful restore; the application must then sign everyone out */
    public static Node build(AppShell shell, Session session, BackupService service,
                             Consumer<RestoreResult> onRestored) {
        return new BackupPage(shell, session, service, onRestored).create();
    }

    private Node create() {
        backupNow.getStyleClass().add("primary");
        backupNow.setOnAction(e -> backUp());
        shell.setActions(backupNow);

        table.addTextColumn("Saved", b -> DisplayFormats.dateTime(b.created().toString()));
        table.addColumn(BadgeColumn.of("Type", b -> b.kind().label(), b -> kind(b.kind())));
        table.addTextColumn("File", BackupInfo::fileName);
        table.addTextColumn("Size", b -> BackupService.humanSize(b.sizeBytes()));
        table.setEmptyState(Icon.BACKUP, "No backups yet",
                "Choose \"Back up now\" to save the first one. Backups are saved in the backup folder shown above.");
        table.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateButtons());

        verify.setOnAction(e -> verifySelected());
        restoreSelected.getStyleClass().add("danger");
        restoreSelected.setOnAction(e -> restore(selected() == null ? null : selected().path()));
        restoreOther.setOnAction(e -> chooseAndRestore());

        for (Label l : new Label[]{folder, latest, automatic}) l.setWrapText(true);
        problem.getStyleClass().add("error");
        problem.setWrapText(true);
        problem.setManaged(false);
        problem.setVisible(false);
        Label title = new Label("Backup status");
        title.getStyleClass().add("section-title");
        VBox status = new VBox(8, title, folder, latest, automatic, problem);
        status.getStyleClass().addAll("card", "card-tight");

        Label hint = new Label("A backup is a complete copy of all library records in one file. Restoring replaces "
                + "everything with the contents of the chosen backup, so a safety copy of the current data is saved first. "
                + "Backup folder, automatic backups and how many to keep are set under System Settings.");
        hint.getStyleClass().add("muted");
        hint.setWrapText(true);

        HBox actions = new HBox(10, verify, restoreSelected, restoreOther);
        VBox root = new VBox(14, status, actions, table, pager, hint);
        VBox.setVgrow(table, javafx.scene.layout.Priority.ALWAYS);
        updateButtons();
        loadStatus();
        loadList();
        return root;
    }

    // ------------------------------------------------------------------ loading

    private void loadStatus() {
        Task<Status> task = new Task<>() {
            @Override protected Status call() {
                return service.status(session);
            }
        };
        task.setOnSucceeded(e -> showStatus(task.getValue()));
        task.setOnFailed(e -> {
            log.warn("Could not read the backup status: {}", task.getException().toString());
            showProblem(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "backup-status");
    }

    private void showStatus(Status s) {
        folder.setText("Backup folder: " + s.folder() + (s.customFolder() ? "" : "  (default)"));
        latest.setText(s.latest() == null
                ? "Last backup: none yet."
                : "Last backup: " + DisplayFormats.dateTime(s.latest().created().toString()) + " ("
                        + s.latest().kind().label().toLowerCase(java.util.Locale.ROOT) + ").");
        if (!s.autoEnabled()) {
            automatic.setText("Automatic backups: off.");
        } else {
            automatic.setText("Automatic backups: " + ("WEEKLY".equals(s.schedule()) ? "once a week" : "once a day")
                    + ", keeping the newest " + s.retention() + ". They are made while the application is open"
                    + (s.latestAutomatic() == null ? "." : "; the last was "
                    + DisplayFormats.dateTime(s.latestAutomatic().created().toString()) + "."));
        }
        if (s.folderProblem().isEmpty()) hideProblem(); else showProblem(s.folderProblem());
    }

    private void loadList() {
        int token = ++loadToken;
        table.showLoading();
        int offset = pager.getOffset();
        Task<PageResult<BackupInfo>> task = new Task<>() {
            @Override protected PageResult<BackupInfo> call() {
                return service.list(session, offset, PAGE_SIZE);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            PageResult<BackupInfo> result = task.getValue();
            int before = pager.getPage();
            pager.setTotal(result.total());
            if (pager.getPage() != before) {
                loadList();
                return;
            }
            table.showItems(result.items());
            updateButtons();
        });
        task.setOnFailed(e -> {
            if (token != loadToken) return;
            log.warn("Could not list backups: {}", task.getException().toString());
            table.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "list-backups");
    }

    // ------------------------------------------------------------------ actions

    private void backUp() {
        setBusy(true);
        Task<BackupInfo> task = new Task<>() {
            @Override protected BackupInfo call() {
                return service.backupNow(session);
            }
        };
        task.setOnSucceeded(e -> {
            setBusy(false);
            Toasts.success("Backup saved: " + task.getValue().fileName());
            pager.reset();
            loadStatus();
            loadList();
        });
        task.setOnFailed(e -> {
            setBusy(false);
            failed("Backup failed", task.getException());
            loadStatus();
        });
        start(task, "backup-now");
    }

    private void verifySelected() {
        BackupInfo b = selected();
        if (b == null) return;
        setBusy(true);
        Task<Inspection> task = new Task<>() {
            @Override protected Inspection call() {
                return service.verify(session, b.path());
            }
        };
        task.setOnSucceeded(e -> {
            setBusy(false);
            Inspection r = task.getValue();
            AppDialog.message(window(), r.ok() ? "Backup is good" : "Backup has a problem",
                    r.ok() ? b.fileName() + " passed every check and can be restored."
                            : b.fileName() + " cannot be restored. " + r.problem());
        });
        task.setOnFailed(e -> {
            setBusy(false);
            failed("Could not check the backup", task.getException());
        });
        start(task, "verify-backup");
    }

    private void chooseAndRestore() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Choose a backup file");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("Backup files (*.db)", "*.db"),
                new FileChooser.ExtensionFilter("All files", "*.*"));
        File file = chooser.showOpenDialog(window());
        if (file != null) restore(file.toPath());
    }

    private void restore(Path source) {
        if (source == null) return;
        String name = source.getFileName() == null ? source.toString() : source.getFileName().toString();
        if (!AppDialog.confirm(window(), "Restore this backup?",
                "Everything in the library (books, students, loans, accounts and settings) will be replaced with the "
                        + "contents of " + name + ". Anything added since that backup will be gone.\n\n"
                        + "A safety copy of the current data is saved first, and everyone will be signed out when "
                        + "the restore finishes.",
                "Restore", true)) return;
        setBusy(true);
        Task<RestoreResult> task = new Task<>() {
            @Override protected RestoreResult call() {
                return service.restore(session, source);
            }
        };
        task.setOnSucceeded(e -> {
            setBusy(false);
            onRestored.accept(task.getValue());
        });
        task.setOnFailed(e -> {
            setBusy(false);
            failed("Restore failed", task.getException());
            loadStatus();
            loadList();
        });
        start(task, "restore-backup");
    }

    private void failed(String title, Throwable t) {
        log.warn("{}: {}", title, t.toString());
        AppDialog.message(window(), title, GlobalExceptionHandler.userMessage(t));
    }

    // ------------------------------------------------------------------ small helpers

    private BackupInfo selected() {
        return table.getTable().getSelectionModel().getSelectedItem();
    }

    private void setBusy(boolean value) {
        busy = value;
        backupNow.setDisable(value);
        restoreOther.setDisable(value);
        updateButtons();
    }

    private void updateButtons() {
        boolean none = selected() == null;
        verify.setDisable(busy || none);
        restoreSelected.setDisable(busy || none);
    }

    private void showProblem(String text) {
        problem.setText(text);
        problem.setManaged(true);
        problem.setVisible(true);
    }

    private void hideProblem() {
        problem.setText("");
        problem.setManaged(false);
        problem.setVisible(false);
    }

    private static Kind kind(BackupKind k) {
        return switch (k) {
            case MANUAL -> Kind.INFO;
            case AUTOMATIC -> Kind.SUCCESS;
            case SAFETY -> Kind.WARNING;
        };
    }

    private Window window() {
        return shell.getScene() == null ? null : shell.getScene().getWindow();
    }

    private static void start(Task<?> task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
