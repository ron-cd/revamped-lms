package com.librarymanagement;

import com.librarymanagement.config.AppPaths;
import com.librarymanagement.controllers.AuditLogPage;
import com.librarymanagement.controllers.BackupPage;
import com.librarymanagement.controllers.BooksPage;
import com.librarymanagement.controllers.IssuePage;
import com.librarymanagement.controllers.NotificationsPage;
import com.librarymanagement.controllers.DashboardPage;
import com.librarymanagement.controllers.HistoryPage;
import com.librarymanagement.controllers.ReportsPage;
import com.librarymanagement.controllers.ReturnPage;
import com.librarymanagement.controllers.SettingsPage;
import com.librarymanagement.controllers.LoginController;
import com.librarymanagement.controllers.PasswordChangeScreen;
import com.librarymanagement.controllers.SetupController;
import com.librarymanagement.controllers.StudentsPage;
import com.librarymanagement.controllers.UsersPage;
import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.BackupRepository;
import com.librarymanagement.database.repositories.BookRepository;
import com.librarymanagement.database.repositories.DashboardRepository;
import com.librarymanagement.database.repositories.CirculationRepository;
import com.librarymanagement.database.repositories.NotificationRepository;
import com.librarymanagement.database.repositories.ReportRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.StudentRepository;
import com.librarymanagement.database.repositories.TransactionRepository;
import com.librarymanagement.database.repositories.UserRepository;
import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.navigation.Navigator;
import com.librarymanagement.navigation.Page;
import com.librarymanagement.navigation.SessionWatcher;
import com.librarymanagement.security.PasswordHasher;
import com.librarymanagement.security.Permission;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuditService;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.BackupService;
import com.librarymanagement.services.BookService;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.DashboardService;
import com.librarymanagement.services.NotificationService;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.services.SettingsService;
import com.librarymanagement.services.ReportService;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.TransactionService;
import com.librarymanagement.services.UserService;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.GalleryPage;
import com.librarymanagement.ui.PasswordChangeForm;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.GlobalExceptionHandler;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.concurrent.Task;
import javafx.scene.Parent;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Set;

public class Main extends Application {

    private Logger log;
    private Stage stage;
    private Navigator nav;
    private AuthService auth;
    private UserService userService;
    private StudentService studentService;
    private BookService bookService;
    private CirculationService circulationService;
    private TransactionService transactionService;
    private DashboardService dashboardService;
    private SettingsService settingsService;
    private AuditService auditService;
    private NotificationService notificationService;
    private BackupService backupService;
    private ReportService reportService;
    private Timeline notificationTimer;
    private Timeline backupTimer;
    private SessionWatcher watcher;

    @Override
    public void start(Stage stage) throws Exception {
        AppPaths paths = AppPaths.resolve();
        paths.ensureDirectories();
        System.setProperty("lms.log.dir", paths.logs().toString()); // read by logback.xml
        log = LoggerFactory.getLogger(Main.class);
        GlobalExceptionHandler.install();

        DatabaseManager db = new DatabaseManager(paths.dbFile());
        MigrationRunner migrations = new MigrationRunner(db);
        int applied = migrations.migrate();
        log.info("Database ready (migrations applied this run: {})", applied);

        UserRepository users = new UserRepository();
        AuditRepository audit = new AuditRepository();
        PasswordHasher hasher = new PasswordHasher();
        Clock clock = Clock.systemUTC();
        SetupService setup = new SetupService(db, users, audit, hasher);
        this.auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        this.userService = new UserService(db, users, audit, hasher, clock);
        this.studentService = new StudentService(db, new StudentRepository(), new SettingsRepository(), audit, clock);
        this.bookService = new BookService(db, new BookRepository(), audit, clock);
        this.circulationService = new CirculationService(db, new CirculationRepository(), new StudentRepository(),
                new SettingsRepository(), audit, clock);
        this.transactionService = new TransactionService(db, new TransactionRepository(), new CirculationRepository(),
                audit, clock);
        this.dashboardService = new DashboardService(db, new DashboardRepository(), clock);
        this.settingsService = new SettingsService(db, new SettingsRepository(), audit);
        settingsService.applyDisplayFormats();
        this.auditService = new AuditService(db, audit, ZoneId.systemDefault());
        this.notificationService = new NotificationService(db, new NotificationRepository(), audit,
                new SettingsRepository(), clock);

        this.backupService = new BackupService(db, new BackupRepository(), migrations, audit,
                new SettingsRepository(), clock, paths.dbFile(), paths.backups());
        this.reportService = new ReportService(db, new ReportRepository(), new SettingsRepository(), audit, clock,
                paths.reports());

        this.stage = stage;
        stage.setTitle("Library Management System");
        stage.setMinWidth(900);
        stage.setMinHeight(640);
        this.nav = new Navigator(stage);

        if (setup.isSetupRequired()) {
            nav.<SetupController>show("setup.fxml", c -> c.init(setup,
                    () -> showLogin("Administrator account created. Sign in to continue.")));
        } else {
            showLogin(null);
        }
        stage.show();
        startScheduledBackups();
    }

    /**
     * Automatic backups: checked when the application starts and then every half hour while it stays open. The
     * service decides whether one is due (and does nothing when automatic backups are off).
     */
    private void startScheduledBackups() {
        runScheduledBackupCheck();
        backupTimer = new Timeline(new KeyFrame(Duration.minutes(30), e -> runScheduledBackupCheck()));
        backupTimer.setCycleCount(Timeline.INDEFINITE);
        backupTimer.play();
    }

    private void runScheduledBackupCheck() {
        Thread thread = new Thread(backupService::runScheduledBackupIfDue, "scheduled-backup");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * The database file was replaced: whoever was signed in may not exist in it, so nobody is signed out through the
     * normal path (that would write to the restored data). Show what happened and go to the sign-in screen.
     */
    private void onRestored(Session session, BackupService.RestoreResult result) {
        stopNotificationTimer();
        if (watcher != null) watcher.stop();
        session.end();
        settingsService.applyDisplayFormats();
        AppDialog.message(stage, "Backup restored",
                "The library data was restored from " + result.restoredFrom() + ".\n\nThe data from before the restore "
                        + "was saved as " + result.safetyBackup() + " in the backup folder. Sign in again to continue.");
        showLogin("Backup restored. Sign in with an account from that backup.");
    }

    private void showLogin(String notice) {
        stopNotificationTimer();
        nav.<LoginController>show("login.fxml", c -> {
            c.init(auth, this::onSignedIn);
            c.setNotice(notice);
        });
    }

    /** A temporary password must be replaced before anything else is reachable. */
    private void onSignedIn(Session session) {
        if (session.mustChangePassword()) {
            show(PasswordChangeScreen.build(userService, session,
                    () -> showShell(session), () -> signOut(session)), session);
        } else {
            showShell(session);
        }
    }

    private void showShell(Session session) {
        stopNotificationTimer();
        AppShell shell = new AppShell();
        shell.register(Page.DASHBOARD, () -> DashboardPage.build(shell, session, dashboardService));
        shell.register(Page.ISSUE, () -> IssuePage.build(session, circulationService, studentService, bookService));
        shell.register(Page.RETURN, () -> ReturnPage.build(session, circulationService));
        shell.register(Page.HISTORY, () -> HistoryPage.build(session, transactionService));
        shell.register(Page.BOOKS, () -> BooksPage.build(shell, session, bookService));
        shell.register(Page.STUDENTS, () -> StudentsPage.build(shell, session, studentService));
        shell.register(Page.USERS, () -> UsersPage.build(shell, session, userService));
        shell.register(Page.SETTINGS, () -> SettingsPage.build(shell, session, settingsService, shell::setLibraryName));
        shell.register(Page.REPORTS, () -> ReportsPage.build(shell, session, reportService, studentService));
        shell.register(Page.AUDIT, () -> AuditLogPage.build(session, auditService));
        shell.register(Page.BACKUP, () -> BackupPage.build(shell, session, backupService, r -> onRestored(session, r)));
        shell.register(Page.NOTIFICATIONS, () -> NotificationsPage.build(shell, session, notificationService,
                () -> updateBell(shell, session, false)));
        shell.register(Page.GALLERY, () -> GalleryPage.build(shell));
        shell.setLibraryName(settingsService.libraryName());

        Set<Page> allowed = EnumSet.noneOf(Page.class);
        for (Page p : Page.values()) if (p.isAllowedFor(session)) allowed.add(p);
        shell.setAllowedPages(allowed);
        shell.setAccount(session.fullName(), session.roleLabel(),
                () -> showChangePasswordDialog(session), () -> signOut(session));

        show(shell, session);
        startNotificationChecks(shell, session);
        shell.navigate(allowed.contains(Page.DASHBOARD) ? Page.DASHBOARD : allowed.iterator().next());
    }

    /**
     * Keeps the bell's count current: the local checks run after every page change and every five minutes while
     * the app stays open. Everything happens in this application; nothing needs the internet.
     */
    private void startNotificationChecks(AppShell shell, Session session) {
        if (!session.has(Permission.NOTIFICATION_VIEW)) return;
        shell.setOnNavigated(() -> updateBell(shell, session, true));
        notificationTimer = new Timeline(new KeyFrame(Duration.minutes(5), e -> updateBell(shell, session, true)));
        notificationTimer.setCycleCount(Timeline.INDEFINITE);
        notificationTimer.play();
    }

    private void stopNotificationTimer() {
        if (notificationTimer != null) {
            notificationTimer.stop();
            notificationTimer = null;
        }
    }

    /** @param check true to run the notification checks first, false to only re-count */
    private void updateBell(AppShell shell, Session session, boolean check) {
        Task<Integer> task = new Task<>() {
            @Override protected Integer call() {
                if (check) notificationService.refresh(session);
                return notificationService.unreadCount(session);
            }
        };
        task.setOnSucceeded(e -> shell.setUnreadCount(task.getValue()));
        task.setOnFailed(e -> log.warn("Could not update notifications: {}", task.getException().toString()));
        Thread thread = new Thread(task, "notifications");
        thread.setDaemon(true);
        thread.start();
    }

    /** Puts a view in the window and (re)starts the inactivity watcher for this session. */
    private void show(Parent root, Session session) {
        if (watcher != null) watcher.stop();
        nav.showRoot(root);
        watcher = new SessionWatcher(stage.getScene(), session, auth.clock(), () -> {
            auth.expire(session);
            showLogin("You were signed out after " + session.timeout().toMinutes() + " minutes of inactivity.");
        });
        watcher.start();
    }

    private void showChangePasswordDialog(Session session) {
        PasswordChangeForm form = new PasswordChangeForm();
        char[][] snapshot = new char[3][];
        boolean changed = AppDialog.form(stage, "Change password", null, form, "Update password",
                () -> {
                    boolean ok = form.validateInput();
                    if (ok) {
                        snapshot[0] = form.current();
                        snapshot[1] = form.newPassword();
                        snapshot[2] = form.confirm();
                    }
                    return ok;
                },
                () -> userService.changeOwnPassword(session, snapshot[0], snapshot[1], snapshot[2]));
        if (changed) Toasts.success("Password updated.");
    }

    private void signOut(Session session) {
        stopNotificationTimer();
        if (watcher != null) watcher.stop();
        auth.logout(session);
        showLogin(null);
    }

    public static void main(String[] args) {
        launch(args);
    }
}
