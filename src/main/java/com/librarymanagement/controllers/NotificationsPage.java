package com.librarymanagement.controllers;

import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.navigation.Page;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.NotificationService;
import com.librarymanagement.services.NotificationService.Destination;
import com.librarymanagement.services.NotificationService.Group;
import com.librarymanagement.services.NotificationService.Level;
import com.librarymanagement.services.NotificationService.NotificationFilter;
import com.librarymanagement.services.NotificationService.NotificationItem;
import com.librarymanagement.services.NotificationService.View;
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
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Notification centre: what needs attention (overdue and due-soon books, borrowing activity, backups, administrative
 * events), with read/unread, archive and "open the related screen". Which notifications a person sees is decided by
 * {@link NotificationService} from their permissions. Everything works offline.
 */
public final class NotificationsPage {

    private static final Logger log = LoggerFactory.getLogger(NotificationsPage.class);
    private static final int PAGE_SIZE = 25;

    private record ViewOption(String label, View value) {
        @Override public String toString() { return label; }
    }

    private record GroupOption(String label, Group value) {
        @Override public String toString() { return label; }
    }

    private final AppShell shell;
    private final Session session;
    private final NotificationService service;
    private final Runnable onChanged;

    private final DataTable<NotificationItem> table = new DataTable<>();
    private final ComboBox<ViewOption> view = new ComboBox<>();
    private final ComboBox<GroupOption> group = new ComboBox<>();
    private final Button readButton = new Button("Mark as read", Icon.CHECK.view(16));
    private final Button openButton = new Button("Open", Icon.EYE.view(16));
    private final Button archiveButton = new Button("Archive");
    private final Button markAllButton = new Button("Mark all as read", Icon.CHECK.view(16));
    private final Button clearButton = new Button("Clear read");
    private final Pager pager = new Pager(PAGE_SIZE, page -> load());
    private boolean resetting;
    private boolean checkFirst = true;
    private int loadToken;

    private NotificationsPage(AppShell shell, Session session, NotificationService service, Runnable onChanged) {
        this.shell = shell;
        this.session = session;
        this.service = service;
        this.onChanged = onChanged;
    }

    /** @param onChanged called after anything that can change the unread count, so the bell can update */
    public static Node build(AppShell shell, Session session, NotificationService service, Runnable onChanged) {
        return new NotificationsPage(shell, session, service, onChanged).create();
    }

    private Node create() {
        table.addColumn(BadgeColumn.of("", n -> n.read() ? "" : "New", n -> Kind.INFO));
        table.addTextColumn("Time", n -> DisplayFormats.dateTime(n.createdUtc()));
        table.addColumn(BadgeColumn.of("Type", n -> n.type().label(), n -> kind(n.type().level())));
        table.addTextColumn("Title", NotificationItem::title);
        table.addTextColumn("Message", NotificationItem::message);
        table.setEmptyState(Icon.BELL, "Nothing to show",
                "You are all caught up. New notifications appear here as books are borrowed, become due or go overdue.");
        table.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateButtons());
        table.getTable().setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) showDetails(selected());
        });

        view.getItems().addAll(new ViewOption("Unread", View.UNREAD), new ViewOption("All", View.ALL),
                new ViewOption("Archived", View.ARCHIVED));
        view.getSelectionModel().selectFirst();
        group.getItems().add(new GroupOption("All types", null));
        for (Group g : service.groupsFor(session)) group.getItems().add(new GroupOption(g.label(), g));
        group.getSelectionModel().selectFirst();
        view.valueProperty().addListener((obs, was, now) -> filtersChanged());
        group.valueProperty().addListener((obs, was, now) -> filtersChanged());

        readButton.setOnAction(e -> toggleRead());
        openButton.setOnAction(e -> openRelated(selected()));
        archiveButton.setOnAction(e -> archiveOrRestore());
        markAllButton.setOnAction(e -> markAllRead());
        clearButton.setOnAction(e -> clearRead());
        shell.setActions(clearButton, markAllButton);

        view.setPrefWidth(150);
        group.setPrefWidth(240);
        Label spacer = new Label();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox filters = new HBox(12, new Label("Show"), view, group, spacer);
        filters.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        HBox actions = new HBox(10, readButton, openButton, archiveButton);

        VBox root = new VBox(14, filters, actions, table, pager);
        VBox.setVgrow(table, Priority.ALWAYS);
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

    private void load() {
        int token = ++loadToken;
        table.showLoading();
        ViewOption v = view.getValue();
        GroupOption g = group.getValue();
        NotificationFilter filter = new NotificationFilter(v == null ? View.UNREAD : v.value(),
                g == null ? null : g.value());
        int offset = pager.getOffset();
        boolean check = checkFirst;
        checkFirst = false;

        Task<PageResult<NotificationItem>> task = new Task<>() {
            @Override protected PageResult<NotificationItem> call() {
                if (check) service.refresh(session); // make sure the list is up to date when the screen opens
                return service.list(session, filter, offset, PAGE_SIZE);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != loadToken) return;
            PageResult<NotificationItem> result = task.getValue();
            int before = pager.getPage();
            pager.setTotal(result.total());
            if (pager.getPage() != before) {
                load();
                return;
            }
            table.showItems(result.items());
            updateButtons();
            if (check) onChanged.run();
        });
        task.setOnFailed(e -> {
            if (token != loadToken) return;
            log.warn("Could not load notifications: {}", task.getException().toString());
            table.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "load-notifications");
    }

    // ------------------------------------------------------------------ actions

    private void toggleRead() {
        NotificationItem n = selected();
        if (n == null) return;
        run(() -> service.setRead(session, n.id(), !n.read()), null);
    }

    private void archiveOrRestore() {
        NotificationItem n = selected();
        if (n == null) return;
        if (n.archived()) run(() -> service.restore(session, n.id()), "Notification restored.");
        else run(() -> service.archive(session, n.id()), "Notification archived.");
    }

    private void markAllRead() {
        Task<Integer> task = new Task<>() {
            @Override protected Integer call() {
                return service.markAllRead(session);
            }
        };
        task.setOnSucceeded(e -> {
            Toasts.success(task.getValue() == 0 ? "There was nothing to mark as read."
                    : "Marked " + task.getValue() + (task.getValue() == 1 ? " notification" : " notifications") + " as read.");
            changed();
        });
        task.setOnFailed(e -> failed(task.getException()));
        start(task, "mark-all-read");
    }

    private void clearRead() {
        if (!AppDialog.confirm(window(), "Clear read notifications",
                "Archive every notification you have already read? You can still find them under \"Archived\".",
                "Clear read", false)) return;
        Task<Integer> task = new Task<>() {
            @Override protected Integer call() {
                return service.archiveRead(session);
            }
        };
        task.setOnSucceeded(e -> {
            Toasts.success(task.getValue() == 0 ? "There were no read notifications to clear."
                    : "Archived " + task.getValue() + (task.getValue() == 1 ? " notification." : " notifications."));
            changed();
        });
        task.setOnFailed(e -> failed(task.getException()));
        start(task, "clear-read");
    }

    private void run(Runnable change, String successMessage) {
        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                change.run();
                return null;
            }
        };
        task.setOnSucceeded(e -> {
            if (successMessage != null) Toasts.success(successMessage);
            changed();
        });
        task.setOnFailed(e -> failed(task.getException()));
        start(task, "notification-change");
    }

    private void changed() {
        load();
        onChanged.run();
    }

    private void failed(Throwable t) {
        log.warn("Notification action failed: {}", t.toString());
        AppDialog.message(window(), "Could not complete that", GlobalExceptionHandler.userMessage(t));
        load();
    }

    private void openRelated(NotificationItem n) {
        if (n == null) return;
        Page page = pageFor(n.destination());
        if (page == null || !page.isAllowedFor(session)) return;
        if (!n.read()) {
            run(() -> service.setRead(session, n.id(), true), null);
        }
        shell.navigate(page);
    }

    private void showDetails(NotificationItem n) {
        if (n == null) return;
        if (!n.read()) run(() -> service.setRead(session, n.id(), true), null);

        Label title = new Label(n.title());
        title.getStyleClass().add("section-title");
        title.setWrapText(true);
        Label message = new Label(n.message());
        message.getStyleClass().add("info-value");
        message.setWrapText(true);
        message.setMaxWidth(Double.MAX_VALUE);
        Label meta = new Label(n.type().label() + "  |  " + DisplayFormats.dateTime(n.createdUtc())
                + (n.archived() ? "  |  Archived" : ""));
        meta.getStyleClass().add("muted");

        VBox box = new VBox(12, title, meta, message);
        box.setPrefWidth(480);
        AppDialog.view(window(), "Notification", box, 540);
    }

    // ------------------------------------------------------------------ helpers

    private void updateButtons() {
        NotificationItem n = selected();
        readButton.setDisable(n == null || n.archived());
        readButton.setText(n != null && !n.read() ? "Mark as read" : "Mark as unread");
        archiveButton.setDisable(n == null);
        archiveButton.setText(n != null && n.archived() ? "Restore" : "Archive");
        Page page = n == null ? null : pageFor(n.destination());
        openButton.setDisable(page == null || !page.isAllowedFor(session));
        boolean archivedView = view.getValue() != null && view.getValue().value() == View.ARCHIVED;
        markAllButton.setDisable(archivedView);
        clearButton.setDisable(archivedView);
    }

    private static Page pageFor(Destination destination) {
        return switch (destination) {
            case RETURN_BOOK -> Page.RETURN;
            case TRANSACTION_HISTORY -> Page.HISTORY;
            case AUDIT_LOGS -> Page.AUDIT;
            case NONE -> null;
        };
    }

    private static Kind kind(Level level) {
        return switch (level) {
            case SUCCESS -> Kind.SUCCESS;
            case WARNING -> Kind.WARNING;
            case DANGER -> Kind.DANGER;
            case INFO -> Kind.INFO;
        };
    }

    private NotificationItem selected() {
        return table.getTable().getSelectionModel().getSelectedItem();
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
