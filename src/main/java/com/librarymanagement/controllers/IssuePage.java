package com.librarymanagement.controllers;

import com.librarymanagement.security.Session;
import com.librarymanagement.services.BookService;
import com.librarymanagement.services.BookService.ArchiveFilter;
import com.librarymanagement.services.BookService.AvailabilityFilter;
import com.librarymanagement.services.BookService.BookView;
import com.librarymanagement.services.BookService.CopyView;
import com.librarymanagement.services.CirculationService;
import com.librarymanagement.services.CirculationService.Eligibility;
import com.librarymanagement.services.CirculationService.IssueReceipt;
import com.librarymanagement.services.CirculationService.IssueRequest;
import com.librarymanagement.services.CirculationService.IssuedItem;
import com.librarymanagement.services.CirculationService.LoanPolicy;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StatusFilter;
import com.librarymanagement.services.StudentService.StudentView;
import com.librarymanagement.ui.BadgeColumn;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.FormField;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.SearchField;
import com.librarymanagement.ui.StatusBadge;
import com.librarymanagement.ui.StatusBadge.Kind;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.GlobalExceptionHandler;
import javafx.animation.PauseTransition;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.concurrent.Task;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.DateCell;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Issue Book: a four-step wizard (student, book copies, details, confirm). The screen only collects choices;
 * every rule is checked by {@link CirculationService}, which also re-checks everything when confirming.
 */
public final class IssuePage {

    private static final Logger log = LoggerFactory.getLogger(IssuePage.class);
    private static final String[] STEP_NAMES = {"1  Student", "2  Books", "3  Details", "4  Confirm"};
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);

    /** A copy chosen for this loan. */
    private record Pick(long copyId, String code, String title, String author) {}

    private final Session session;
    private final CirculationService circulation;
    private final StudentService studentService;
    private final BookService bookService;

    // wizard state
    private StudentView student;
    private Eligibility eligibility;
    private LoanPolicy policy;
    private final ObservableList<Pick> picks = FXCollections.observableArrayList();
    private int step;
    private boolean finished;
    private int studentToken;
    private int bookToken;
    private int copyToken;
    private int eligibilityToken;

    // chrome
    private final Label[] stepLabels = new Label[STEP_NAMES.length];
    private final StackPane stepHost = new StackPane();
    private final Node[] stepPanes = new Node[4];
    private final Button backButton = new Button("Back");
    private final Button nextButton = new Button("Next");
    private final Button cancelButton = new Button("Start over");
    private final Label footerError = new Label();
    private final HBox footer;

    // step 1
    private final SearchField studentSearch = new SearchField("Search by student ID or name");
    private final DataTable<StudentView> studentTable = new DataTable<>();
    private final VBox studentInfo = new VBox(8);
    private final PauseTransition studentDebounce = new PauseTransition(Duration.millis(300));

    // step 2
    private final SearchField bookSearch = new SearchField("Search by title, author, ISBN or copy code");
    private final DataTable<BookView> bookTable = new DataTable<>();
    private final DataTable<CopyView> copyTable = new DataTable<>();
    private final DataTable<Pick> pickTable = new DataTable<>();
    private final Label pickSummary = new Label();
    private final Button addCopyButton = new Button("Add copy", Icon.PLUS.view(16));
    private final Button removePickButton = new Button("Remove");
    private final PauseTransition bookDebounce = new PauseTransition(Duration.millis(300));

    // step 3 and 4
    private final DatePicker dueDate = new DatePicker();
    private final FormField dueField = new FormField("Due date", dueDate);
    private final Label policyHint = new Label();
    private final VBox detailsSummary = new VBox(8);
    private final VBox reviewSummary = new VBox(8);
    private final VBox receipt = new VBox(12);

    private IssuePage(Session session, CirculationService circulation, StudentService studentService,
                      BookService bookService) {
        this.session = session;
        this.circulation = circulation;
        this.studentService = studentService;
        this.bookService = bookService;
        this.footer = new HBox(10);
    }

    public static Node build(Session session, CirculationService circulation, StudentService studentService,
                             BookService bookService) {
        return new IssuePage(session, circulation, studentService, bookService).create();
    }

    // ------------------------------------------------------------------ layout

    private Node create() {
        HBox stepBar = new HBox(8);
        stepBar.getStyleClass().add("step-bar");
        stepBar.setAlignment(Pos.CENTER_LEFT);
        for (int i = 0; i < STEP_NAMES.length; i++) {
            stepLabels[i] = new Label(STEP_NAMES[i]);
            stepLabels[i].getStyleClass().add("step");
            stepBar.getChildren().add(stepLabels[i]);
            if (i < STEP_NAMES.length - 1) {
                Region line = new Region();
                line.getStyleClass().add("step-line");
                line.setPrefWidth(28);
                HBox.setHgrow(line, Priority.NEVER);
                stepBar.getChildren().add(line);
            }
        }

        stepPanes[0] = buildStudentStep();
        stepPanes[1] = buildBookStep();
        stepPanes[2] = buildDetailsStep();
        stepPanes[3] = buildReviewStep();
        stepHost.getChildren().addAll(stepPanes);
        receipt.getStyleClass().add("card");
        stepHost.getChildren().add(receipt);

        footerError.getStyleClass().add("error");
        footerError.setWrapText(true);
        footerError.setVisible(false);
        footerError.setManaged(false);

        backButton.setOnAction(e -> goTo(step - 1));
        nextButton.getStyleClass().add("primary");
        nextButton.setOnAction(e -> next());
        cancelButton.setOnAction(e -> reset());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        footer.getChildren().addAll(cancelButton, spacer, backButton, nextButton);
        footer.setAlignment(Pos.CENTER_RIGHT);

        VBox.setVgrow(stepHost, Priority.ALWAYS);
        VBox root = new VBox(14, stepBar, stepHost, footerError, footer);

        goTo(0);
        loadPolicy();
        loadStudents();
        loadBooks();
        return root;
    }

    private Node buildStudentStep() {
        studentTable.addTextColumn("Student ID", StudentView::studentNo);
        studentTable.addTextColumn("Name", StudentView::displayName);
        studentTable.addTextColumn("Program / strand", StudentView::program);
        studentTable.addTextColumn("Grade", StudentView::grade);
        studentTable.addTextColumn("Section", StudentView::section);
        studentTable.addColumn(BadgeColumn.of("Status", s -> s.active() ? "Active" : "Inactive",
                s -> s.active() ? Kind.SUCCESS : Kind.NEUTRAL));
        studentTable.setEmptyState(Icon.PEOPLE, "No students found", "Try a different ID or name.");
        studentTable.setPrefHeight(250);
        studentTable.setMinHeight(200);
        studentTable.getTable().getSelectionModel().selectedItemProperty()
                .addListener((obs, was, now) -> onStudentSelected(now));

        studentDebounce.setOnFinished(e -> loadStudents());
        studentSearch.textProperty().addListener((obs, was, now) -> studentDebounce.playFromStart());

        studentInfo.getStyleClass().addAll("card", "card-tight");
        studentInfo.setVisible(false);
        studentInfo.setManaged(false);

        Label title = new Label("Select the student who is borrowing");
        title.getStyleClass().add("section-title");
        Label hint = new Label("Showing the first 10 matches. Type more of the ID or name to narrow the list.");
        hint.getStyleClass().add("muted");
        VBox.setVgrow(studentTable, Priority.ALWAYS);
        return new VBox(12, title, studentSearch, hint, studentTable, studentInfo);
    }

    private Node buildBookStep() {
        bookTable.addTextColumn("Title", BookView::title);
        bookTable.addTextColumn("Author", BookView::author);
        bookTable.addTextColumn("Category", BookView::category);
        bookTable.addTextColumn("Available", b -> b.availableCopies() + " of " + b.totalCopies());
        bookTable.setEmptyState(Icon.BOOK, "No available books", "Only books with at least one available copy are listed.");
        bookTable.setPrefHeight(210);
        bookTable.setMinHeight(170);
        bookTable.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> loadCopies(now));

        copyTable.addTextColumn("Copy code", CopyView::code);
        copyTable.addTextColumn("Notes", CopyView::notes);
        copyTable.setEmptyState(Icon.BOOK, "Choose a book", "Its available copies appear here.");
        copyTable.setPrefHeight(210);
        copyTable.setMinHeight(170);
        copyTable.setPrefWidth(300);
        copyTable.setMaxWidth(340);
        copyTable.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateStepButtons());
        copyTable.getTable().setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) addSelectedCopy();
        });

        bookDebounce.setOnFinished(e -> loadBooks());
        bookSearch.textProperty().addListener((obs, was, now) -> bookDebounce.playFromStart());

        addCopyButton.setOnAction(e -> addSelectedCopy());
        removePickButton.setOnAction(e -> {
            Pick p = pickTable.getTable().getSelectionModel().getSelectedItem();
            if (p != null) {
                picks.remove(p);
                refreshPicks();
                loadCopies(bookTable.getTable().getSelectionModel().getSelectedItem());
            }
        });

        pickTable.addTextColumn("Title", Pick::title);
        pickTable.addTextColumn("Author", Pick::author);
        pickTable.addTextColumn("Copy code", Pick::code);
        pickTable.setEmptyState(Icon.ISSUE, "No copies selected yet", "Pick a book, then add one of its copies.");
        pickTable.setPrefHeight(150);
        pickTable.setMinHeight(120);
        pickTable.getTable().getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateStepButtons());
        pickSummary.getStyleClass().add("muted");

        Label title = new Label("Choose the book copies to lend");
        title.getStyleClass().add("section-title");
        HBox pickers = new HBox(14, new VBox(8, bookSearch, bookTable), new VBox(8, new Label("Available copies"), copyTable));
        HBox.setHgrow(pickers.getChildren().get(0), Priority.ALWAYS);
        VBox.setVgrow(bookTable, Priority.ALWAYS);
        HBox pickActions = new HBox(10, addCopyButton, removePickButton, pickSummary);
        pickActions.setAlignment(Pos.CENTER_LEFT);
        return new VBox(12, title, pickers, pickActions, pickTable);
    }

    private Node buildDetailsStep() {
        dueDate.setEditable(false);
        dueDate.setMaxWidth(Double.MAX_VALUE);
        dueDate.setDayCellFactory(picker -> new DateCell() {
            @Override public void updateItem(LocalDate date, boolean empty) {
                super.updateItem(date, empty);
                if (!empty && policy != null && (!date.isAfter(policy.today()) || date.isAfter(policy.latestDueDate()))) {
                    setDisable(true);
                }
            }
        });
        policyHint.getStyleClass().add("muted");
        policyHint.setWrapText(true);
        dueField.setMaxWidth(320);

        Label title = new Label("Set the borrowing details");
        title.getStyleClass().add("section-title");
        detailsSummary.getStyleClass().addAll("card", "card-tight");
        return new VBox(14, title, detailsSummary, dueField, policyHint);
    }

    private Node buildReviewStep() {
        Label title = new Label("Review and confirm");
        title.getStyleClass().add("section-title");
        Label note = new Label("Check the details below. Confirming records the loan and marks the copies as borrowed.");
        note.getStyleClass().add("muted");
        note.setWrapText(true);
        reviewSummary.getStyleClass().addAll("card", "card-tight");
        return new VBox(14, title, note, reviewSummary);
    }

    // ------------------------------------------------------------------ navigation

    private void goTo(int target) {
        step = Math.max(0, Math.min(3, target));
        footerError.setVisible(false);
        footerError.setManaged(false);
        for (int i = 0; i < stepPanes.length; i++) {
            boolean shown = !finished && i == step;
            stepPanes[i].setVisible(shown);
            stepPanes[i].setManaged(shown);
        }
        receipt.setVisible(finished);
        receipt.setManaged(finished);
        for (int i = 0; i < stepLabels.length; i++) {
            stepLabels[i].getStyleClass().removeAll("step-active", "step-done");
            if (finished || i < step) stepLabels[i].getStyleClass().add("step-done");
            else if (i == step) stepLabels[i].getStyleClass().add("step-active");
        }
        footer.setVisible(!finished);
        footer.setManaged(!finished);
        if (step == 2) refreshDetails();
        if (step == 3) refreshReview();
        updateStepButtons();
    }

    private void next() {
        switch (step) {
            case 0, 1 -> goTo(step + 1);
            case 2 -> {
                if (validateDueDate()) goTo(3);
            }
            default -> confirmIssue();
        }
    }

    private void updateStepButtons() {
        backButton.setDisable(step == 0);
        nextButton.setText(step == 3 ? "Confirm and issue" : "Next");
        boolean ready = switch (step) {
            case 0 -> student != null && eligibility != null && eligibility.canBorrow();
            case 1 -> !picks.isEmpty();
            default -> true;
        };
        nextButton.setDisable(!ready);
        addCopyButton.setDisable(copyTable.getTable().getSelectionModel().getSelectedItem() == null || capacityLeft() <= 0);
        removePickButton.setDisable(pickTable.getTable().getSelectionModel().getSelectedItem() == null);
    }

    private int capacityLeft() {
        return eligibility == null ? 0 : eligibility.remaining() - picks.size();
    }

    // ------------------------------------------------------------------ step 1: student

    private void loadStudents() {
        int token = ++studentToken;
        studentTable.showLoading();
        String term = studentSearch.getField().getText();
        Task<PageResult<StudentView>> task = new Task<>() {
            @Override protected PageResult<StudentView> call() {
                return studentService.list(session, term, StatusFilter.ALL, null, 0, 10);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != studentToken) return;
            studentTable.showItems(task.getValue().items());
            // keep the chosen student highlighted when they are still in the list
            if (student != null) {
                for (StudentView s : studentTable.getTable().getItems()) {
                    if (s.id() == student.id()) {
                        studentTable.getTable().getSelectionModel().select(s);
                        break;
                    }
                }
            }
        });
        task.setOnFailed(e -> {
            if (token != studentToken) return;
            log.error("Could not load students", task.getException());
            studentTable.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "issue-students");
    }

    private void onStudentSelected(StudentView selected) {
        if (selected == null) return;   // the list was reloaded; keep the earlier choice
        if (student != null && student.id() != selected.id()) {
            picks.clear();               // a different student has a different limit: choose copies again
            refreshPicks();
        }
        student = selected;
        eligibility = null;
        int token = ++eligibilityToken;
        showStudentInfo(null);
        updateStepButtons();

        Task<Eligibility> task = new Task<>() {
            @Override protected Eligibility call() {
                return circulation.eligibility(session, selected.id());
            }
        };
        task.setOnSucceeded(e -> {
            if (token != eligibilityToken) return;
            eligibility = task.getValue();
            showStudentInfo(eligibility);
            refreshPicks();
            updateStepButtons();
        });
        task.setOnFailed(e -> {
            if (token != eligibilityToken) return;
            log.error("Eligibility check failed", task.getException());
            showStudentInfo(null);
            footerMessage(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "issue-eligibility");
    }

    private void showStudentInfo(Eligibility e) {
        studentInfo.getChildren().clear();
        if (student == null) {
            studentInfo.setVisible(false);
            studentInfo.setManaged(false);
            return;
        }
        studentInfo.setVisible(true);
        studentInfo.setManaged(true);

        Label name = new Label(student.displayName() + "  (" + student.studentNo() + ")");
        name.getStyleClass().add("section-title");
        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(8);
        addInfo(grid, 0, "PROGRAM / STRAND", student.program());
        addInfo(grid, 1, "GRADE AND SECTION", student.grade() + " - " + student.section());
        studentInfo.getChildren().addAll(name, grid);

        if (e == null) {
            Label checking = new Label("Checking eligibility...");
            checking.getStyleClass().add("muted");
            studentInfo.getChildren().add(checking);
            return;
        }
        addInfo(grid, 2, "BORROWED", e.currentLoans() + " of " + e.maxLoans());
        addInfo(grid, 3, "OVERDUE", e.overdueLoans() == 0 ? "None" : e.overdueLoans() + " book(s)");
        HBox status = new HBox(8, StatusBadge.of(e.active() ? "Active" : "Inactive", e.active() ? Kind.SUCCESS : Kind.NEUTRAL));
        if (e.overdueLoans() > 0) status.getChildren().add(StatusBadge.of("Has overdue books", Kind.WARNING));
        studentInfo.getChildren().add(status);
        if (e.canBorrow()) {
            Label ok = new Label("Can borrow " + e.remaining() + " more book" + (e.remaining() == 1 ? "" : "s") + ".");
            ok.getStyleClass().add("success-text");
            studentInfo.getChildren().add(ok);
        } else {
            for (String reason : e.blockers()) {
                Label problem = new Label(reason);
                problem.getStyleClass().add("error");
                problem.setWrapText(true);
                studentInfo.getChildren().add(problem);
            }
        }
    }

    // ------------------------------------------------------------------ step 2: copies

    private void loadBooks() {
        int token = ++bookToken;
        bookTable.showLoading();
        String term = bookSearch.getField().getText();
        Task<PageResult<BookView>> task = new Task<>() {
            @Override protected PageResult<BookView> call() {
                return bookService.list(session, term, null, AvailabilityFilter.AVAILABLE, ArchiveFilter.ACTIVE, 0, 10);
            }
        };
        task.setOnSucceeded(e -> {
            if (token != bookToken) return;
            bookTable.showItems(task.getValue().items());
        });
        task.setOnFailed(e -> {
            if (token != bookToken) return;
            log.error("Could not load books", task.getException());
            bookTable.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "issue-books");
    }

    private void loadCopies(BookView book) {
        int token = ++copyToken;
        if (book == null) {
            copyTable.showItems(List.of());
            updateStepButtons();
            return;
        }
        copyTable.showLoading();
        Task<List<CopyView>> task = new Task<>() {
            @Override protected List<CopyView> call() {
                return bookService.copies(session, book.id());
            }
        };
        task.setOnSucceeded(e -> {
            if (token != copyToken) return;
            List<CopyView> free = task.getValue().stream()
                    .filter(c -> "AVAILABLE".equals(c.status()))
                    .filter(c -> picks.stream().noneMatch(p -> p.copyId() == c.id()))
                    .toList();
            copyTable.showItems(free);
            updateStepButtons();
        });
        task.setOnFailed(e -> {
            if (token != copyToken) return;
            log.error("Could not load copies", task.getException());
            copyTable.showError(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "issue-copies");
    }

    private void addSelectedCopy() {
        CopyView copy = copyTable.getTable().getSelectionModel().getSelectedItem();
        BookView book = bookTable.getTable().getSelectionModel().getSelectedItem();
        if (copy == null || book == null) return;
        if (capacityLeft() <= 0) {
            Toasts.warning("This student has reached the borrowing limit.");
            return;
        }
        picks.add(new Pick(copy.id(), copy.code(), book.title(), book.author()));
        refreshPicks();
        loadCopies(book);
    }

    private void refreshPicks() {
        pickTable.showItems(List.copyOf(picks));
        if (eligibility == null) {
            pickSummary.setText("Choose a student first.");
        } else {
            pickSummary.setText(picks.size() + " selected, up to " + eligibility.remaining() + " allowed for this student");
        }
        updateStepButtons();
    }

    // ------------------------------------------------------------------ step 3 and 4

    private void loadPolicy() {
        Task<LoanPolicy> task = new Task<>() {
            @Override protected LoanPolicy call() {
                return circulation.policy(session);
            }
        };
        task.setOnSucceeded(e -> {
            policy = task.getValue();
            if (dueDate.getValue() == null) dueDate.setValue(policy.defaultDueDate());
        });
        task.setOnFailed(e -> {
            log.error("Could not load loan policy", task.getException());
            footerMessage(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "issue-policy");
    }

    private void refreshDetails() {
        detailsSummary.getChildren().clear();
        if (student == null) return;
        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(8);
        addInfo(grid, 0, "STUDENT", student.displayName() + " (" + student.studentNo() + ")");
        addInfo(grid, 1, "ISSUE DATE", policy == null ? "Today" : fmt(policy.today()));
        detailsSummary.getChildren().add(grid);
        for (Pick p : picks) {
            Label l = new Label(p.title() + "  -  copy " + p.code());
            l.getStyleClass().add("info-value");
            detailsSummary.getChildren().add(l);
        }
        if (policy != null) {
            policyHint.setText("Default loan is " + policy.defaultDays() + " days. The due date can be up to "
                    + policy.maxDays() + " days from today (" + fmt(policy.latestDueDate()) + ").");
            if (dueDate.getValue() == null) dueDate.setValue(policy.defaultDueDate());
        }
    }

    private boolean validateDueDate() {
        LocalDate due = dueDate.getValue();
        if (policy == null) {
            dueField.setError("Loan rules are still loading. Try again in a moment.");
            return false;
        }
        if (due == null) {
            dueField.setError("Choose a due date.");
            return false;
        }
        if (!due.isAfter(policy.today())) {
            dueField.setError("The due date must be after today.");
            return false;
        }
        if (due.isAfter(policy.latestDueDate())) {
            dueField.setError("A loan can be at most " + policy.maxDays() + " days long.");
            return false;
        }
        dueField.clearError();
        return true;
    }

    private void refreshReview() {
        reviewSummary.getChildren().clear();
        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(8);
        addInfo(grid, 0, "STUDENT", student.displayName() + " (" + student.studentNo() + ")");
        addInfo(grid, 1, "ISSUE DATE", fmt(policy.today()));
        addInfo(grid, 2, "DUE DATE", fmt(dueDate.getValue()));
        reviewSummary.getChildren().add(grid);
        Label heading = new Label("COPIES");
        heading.getStyleClass().add("info-label");
        reviewSummary.getChildren().add(heading);
        for (Pick p : picks) {
            Label l = new Label(p.title() + "  -  copy " + p.code());
            l.getStyleClass().add("info-value");
            reviewSummary.getChildren().add(l);
        }
    }

    private void confirmIssue() {
        footerError.setVisible(false);
        footerError.setManaged(false);
        nextButton.setDisable(true);
        backButton.setDisable(true);
        cancelButton.setDisable(true);
        IssueRequest request = new IssueRequest(student.id(), picks.stream().map(Pick::copyId).toList(), dueDate.getValue());

        Task<IssueReceipt> task = new Task<>() {
            @Override protected IssueReceipt call() {
                return circulation.issue(session, request);
            }
        };
        task.setOnSucceeded(e -> {
            cancelButton.setDisable(false);
            showReceipt(task.getValue());
        });
        task.setOnFailed(e -> {
            Throwable t = task.getException();
            log.warn("Issue failed: {}", t.toString());
            cancelButton.setDisable(false);
            footerMessage(GlobalExceptionHandler.userMessage(t));
            updateStepButtons();
        });
        start(task, "issue-confirm");
    }

    private void showReceipt(IssueReceipt r) {
        finished = true;
        receipt.getChildren().clear();
        Label title = new Label(r.items().size() == 1 ? "Book issued" : r.items().size() + " books issued");
        title.getStyleClass().add("page-title");
        HBox head = new HBox(10, Icon.CHECK.view(24, "icon-success"), title);
        head.setAlignment(Pos.CENTER_LEFT);

        GridPane grid = new GridPane();
        grid.setHgap(32);
        grid.setVgap(8);
        addInfo(grid, 0, "STUDENT", r.studentName() + " (" + r.studentNo() + ")");
        addInfo(grid, 1, "ISSUE DATE", fmt(LocalDate.parse(r.issueDate())));
        addInfo(grid, 2, "TRANSACTION", "#" + r.transactionId());
        receipt.getChildren().addAll(head, grid);
        for (IssuedItem item : r.items()) {
            Label l = new Label(item.bookTitle() + "  -  copy " + item.copyCode() + "  -  due " + fmt(LocalDate.parse(item.dueDate())));
            l.getStyleClass().add("info-value");
            receipt.getChildren().add(l);
        }
        Button again = new Button("Issue another book");
        again.getStyleClass().add("primary");
        again.setOnAction(e -> reset());
        receipt.getChildren().add(again);
        Toasts.success("Loan recorded.");
        goTo(0);
    }

    // ------------------------------------------------------------------ helpers

    private void reset() {
        finished = false;
        student = null;
        eligibility = null;
        picks.clear();
        studentTable.getTable().getSelectionModel().clearSelection();
        studentSearch.getField().clear();
        bookSearch.getField().clear();
        bookTable.getTable().getSelectionModel().clearSelection();
        copyTable.showItems(List.of());
        showStudentInfo(null);
        refreshPicks();
        dueDate.setValue(policy == null ? null : policy.defaultDueDate());
        dueField.clearError();
        loadPolicy();
        loadStudents();
        loadBooks();
        goTo(0);
    }

    private void footerMessage(String message) {
        footerError.setText(message);
        footerError.setVisible(true);
        footerError.setManaged(true);
    }

    private static void addInfo(GridPane grid, int column, String label, String value) {
        Label l = new Label(label);
        l.getStyleClass().add("info-label");
        Label v = new Label(value);
        v.getStyleClass().add("info-value");
        v.setWrapText(true);
        grid.add(new VBox(2, l, v), column, 0);
    }

    private static String fmt(LocalDate date) {
        return date == null ? "" : date.format(DATE_FORMAT);
    }

    private static void start(Task<?> task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
