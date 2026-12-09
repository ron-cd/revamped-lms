package com.librarymanagement.controllers;

import com.librarymanagement.navigation.AppShell;
import com.librarymanagement.reports.ReportDocument;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.ReportService;
import com.librarymanagement.services.ReportService.Format;
import com.librarymanagement.services.ReportService.Request;
import com.librarymanagement.services.ReportType;
import com.librarymanagement.services.ReportType.Group;
import com.librarymanagement.services.StudentService;
import com.librarymanagement.services.StudentService.StatusFilter;
import com.librarymanagement.services.StudentService.StudentView;
import com.librarymanagement.ui.AppDialog;
import com.librarymanagement.ui.DataTable;
import com.librarymanagement.ui.FormField;
import com.librarymanagement.ui.Icon;
import com.librarymanagement.ui.Pager;
import com.librarymanagement.ui.SearchField;
import com.librarymanagement.ui.Toasts;
import com.librarymanagement.utils.GlobalExceptionHandler;
import javafx.animation.PauseTransition;
import javafx.concurrent.Task;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TableColumn;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Reports and Analytics: choose a group and a report, set the period (and the student for a student report),
 * generate, read the result on screen, and save it as PDF or CSV. All building and saving is done by
 * {@link ReportService}; the screen shows the finished report and saves exactly what it shows.
 */
public final class ReportsPage {

    private static final Logger log = LoggerFactory.getLogger(ReportsPage.class);
    private static final int PAGE_SIZE = 25;
    private static final int PICKER_PAGE_SIZE = 8;

    private final AppShell shell;
    private final Session session;
    private final ReportService service;
    private final StudentService students;

    private final ComboBox<Group> group = new ComboBox<>();
    private final ComboBox<ReportType> report = new ComboBox<>();
    private final Label description = new Label();
    private final DatePicker from = new DatePicker();
    private final DatePicker to = new DatePicker();
    private final HBox rangeRow = new HBox(10);
    private final HBox studentRow = new HBox(10);
    private final Label studentLabel = new Label("No student chosen");
    private final Button generate = new Button("Generate report", Icon.CHART.view(16));
    private final Label problem = new Label();

    private final VBox result = new VBox(12);
    private final Label meta = new Label();
    private final FlowPane summary = new FlowPane(10, 10);
    private final DataTable<List<String>> table = new DataTable<>();
    private final Pager pager = new Pager(PAGE_SIZE, page -> showPage());
    private final Label note = new Label();
    private final Button savePdf = new Button("Save as PDF...", Icon.BACKUP.view(16));
    private final Button saveCsv = new Button("Save as CSV...", Icon.BACKUP.view(16));

    private ReportDocument current;
    private StudentView chosenStudent;
    private boolean busy;
    private int token;

    private ReportsPage(AppShell shell, Session session, ReportService service, StudentService students) {
        this.shell = shell;
        this.session = session;
        this.service = service;
        this.students = students;
    }

    public static Node build(AppShell shell, Session session, ReportService service, StudentService students) {
        return new ReportsPage(shell, session, service, students).create();
    }

    private Node create() {
        group.getItems().addAll(Group.values());
        group.setConverter(new javafx.util.StringConverter<>() {
            @Override public String toString(Group g) { return g == null ? "" : g.title(); }
            @Override public Group fromString(String s) { return null; }
        });
        group.getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> groupChanged());
        report.getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> reportChanged());

        description.getStyleClass().add("muted");
        description.setWrapText(true);

        from.setPromptText("First day");
        to.setPromptText("Last day");
        Button thisMonth = preset("This month", () -> setRange(service.today().withDayOfMonth(1), service.today()));
        Button last30 = preset("Last 30 days", () -> setRange(service.today().minusDays(29), service.today()));
        Button thisYear = preset("This year", () -> setRange(service.today().withDayOfYear(1), service.today()));
        rangeRow.setAlignment(Pos.BOTTOM_LEFT);
        rangeRow.getChildren().addAll(new FormField("From", from), new FormField("To", to), thisMonth, last30, thisYear);

        Button chooseStudent = new Button("Choose student...", Icon.PEOPLE.view(16));
        chooseStudent.setOnAction(e -> pickStudent());
        studentLabel.getStyleClass().add("muted");
        studentRow.setAlignment(Pos.CENTER_LEFT);
        studentRow.getChildren().addAll(chooseStudent, studentLabel);

        generate.getStyleClass().add("primary");
        generate.setOnAction(e -> generate());
        problem.getStyleClass().add("error");
        problem.setWrapText(true);
        hide(problem);

        VBox picker = new VBox(12,
                new HBox(12, new FormField("Report type", group), new FormField("Report", report)),
                description, rangeRow, studentRow, generate, problem);
        picker.getStyleClass().addAll("card", "card-tight");
        group.setPrefWidth(200);
        report.setPrefWidth(320);

        meta.getStyleClass().add("muted");
        meta.setWrapText(true);
        note.getStyleClass().add("muted");
        note.setWrapText(true);
        table.setMinHeight(260);
        table.setPrefHeight(480);
        savePdf.getStyleClass().add("primary");
        savePdf.setOnAction(e -> save(Format.PDF));
        saveCsv.setOnAction(e -> save(Format.CSV));
        HBox saveRow = new HBox(10, savePdf, saveCsv);
        saveRow.setAlignment(Pos.CENTER_LEFT);
        result.getChildren().addAll(meta, summary, table, pager, note, saveRow);
        VBox.setVgrow(table, Priority.ALWAYS);
        hide(result);

        VBox root = new VBox(14, picker, result);
        root.setMaxWidth(1100);
        ScrollPane scroll = new ScrollPane(root);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);

        group.getSelectionModel().selectFirst();
        return scroll;
    }

    // ------------------------------------------------------------------ choosing

    private void groupChanged() {
        Group g = group.getValue();
        report.getItems().setAll(g == null ? List.of() : ReportType.in(g));
        report.getSelectionModel().selectFirst();
    }

    private void reportChanged() {
        ReportType type = report.getValue();
        description.setText(type == null ? "" : type.description());
        setVisible(rangeRow, type != null && type.usesRange());
        setVisible(studentRow, type != null && type.usesStudent());
        if (type != null && type.usesRange() && from.getValue() == null && to.getValue() == null) {
            setRange(service.today().withDayOfMonth(1), service.today());
        }
        hide(problem);
    }

    private void setRange(LocalDate first, LocalDate last) {
        from.setValue(first);
        to.setValue(last);
    }

    private static Button preset(String text, Runnable action) {
        Button b = new Button(text);
        b.setOnAction(e -> action.run());
        return b;
    }

    // ------------------------------------------------------------------ student picker

    private void pickStudent() {
        SearchField search = new SearchField("Search by student ID or name");
        DataTable<StudentView> list = new DataTable<>();
        list.addTextColumn("Student ID", StudentView::studentNo);
        list.addTextColumn("Name", StudentView::displayName);
        list.addTextColumn("Grade", StudentView::grade);
        list.addTextColumn("Section", StudentView::section);
        list.setEmptyState(Icon.PEOPLE, "No students found", "Try a different name or student ID.");
        list.setPrefHeight(300);
        int[] pickerToken = {0};
        Runnable[] load = new Runnable[1];
        Pager listPager = new Pager(PICKER_PAGE_SIZE, page -> load[0].run());
        load[0] = () -> {
            int mine = ++pickerToken[0];
            list.showLoading();
            String text = search.textProperty().get();
            int offset = listPager.getOffset();
            Task<PageResult<StudentView>> task = new Task<>() {
                @Override protected PageResult<StudentView> call() {
                    return students.list(session, text, StatusFilter.ALL, null, offset, PICKER_PAGE_SIZE);
                }
            };
            task.setOnSucceeded(e -> {
                if (mine != pickerToken[0]) return;
                PageResult<StudentView> r = task.getValue();
                listPager.setTotal(r.total());
                list.showItems(r.items());
            });
            task.setOnFailed(e -> {
                if (mine != pickerToken[0]) return;
                log.warn("Could not list students: {}", task.getException().toString());
                list.showError(GlobalExceptionHandler.userMessage(task.getException()));
            });
            start(task, "report-students");
        };
        PauseTransition debounce = new PauseTransition(Duration.millis(300));
        debounce.setOnFinished(e -> {
            listPager.reset();
            load[0].run();
        });
        search.textProperty().addListener((obs, was, now) -> debounce.playFromStart());

        AtomicReference<StudentView> picked = new AtomicReference<>();
        Label hint = new Label("Select a student, then choose Use student.");
        hint.getStyleClass().add("muted");
        VBox content = new VBox(10, search, list, listPager, hint);
        load[0].run();

        boolean chosen = AppDialog.form(window(), "Choose a student", "The report will list this student's borrowing.",
                content, "Use student", () -> {
                    StudentView selected = list.getTable().getSelectionModel().getSelectedItem();
                    if (selected == null) {
                        hint.setText("Select a student from the list first.");
                        if (!hint.getStyleClass().contains("error")) hint.getStyleClass().add("error");
                        return false;
                    }
                    picked.set(selected);
                    return true;
                }, () -> { }, 620);
        if (chosen && picked.get() != null) {
            chosenStudent = picked.get();
            studentLabel.setText(chosenStudent.displayName() + " (" + chosenStudent.studentNo() + ")");
            studentLabel.getStyleClass().remove("muted");
            hide(problem);
        }
    }

    // ------------------------------------------------------------------ generating

    private void generate() {
        ReportType type = report.getValue();
        if (type == null || busy) return;
        Request request = new Request(type, from.getValue(), to.getValue(),
                chosenStudent == null ? null : chosenStudent.id());
        if (type.usesStudent() && chosenStudent == null) {
            showProblem("Choose a student first.");
            return;
        }
        hide(problem);
        setBusy(true);
        int mine = ++token;
        Task<ReportDocument> task = new Task<>() {
            @Override protected ReportDocument call() {
                return service.generate(session, request);
            }
        };
        task.setOnSucceeded(e -> {
            if (mine != token) return;
            setBusy(false);
            show(task.getValue());
        });
        task.setOnFailed(e -> {
            if (mine != token) return;
            setBusy(false);
            log.warn("Report failed: {}", task.getException().toString());
            showProblem(GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "generate-report");
    }

    private void show(ReportDocument doc) {
        current = doc;
        StringBuilder text = new StringBuilder(doc.libraryName()).append("  |  ").append(doc.period());
        if (!doc.subject().isBlank()) text.append("  |  ").append(doc.subject());
        text.append("  |  Generated ").append(doc.generated()).append(" by ").append(doc.generatedBy());
        meta.setText(text.toString());

        summary.getChildren().clear();
        for (ReportDocument.Stat s : doc.summary()) {
            Label value = new Label(s.value());
            value.getStyleClass().add("stat-value");
            Label label = new Label(s.label());
            label.getStyleClass().add("stat-label");
            VBox box = new VBox(2, value, label);
            box.getStyleClass().addAll("card", "card-tight", "stat-card");
            summary.getChildren().add(box);
        }

        table.getTable().getColumns().clear();
        for (int i = 0; i < doc.columns().size(); i++) {
            int index = i;
            ReportDocument.Column c = doc.columns().get(i);
            TableColumn<List<String>, String> column = table.addTextColumn(c.title(), row -> row.get(index));
            column.setPrefWidth(Math.max(70, c.weight() * 9));
            column.setSortable(false);
            if (c.align() == ReportDocument.Align.RIGHT) column.setStyle("-fx-alignment: CENTER-RIGHT;");
        }
        table.setEmptyState(Icon.CHART, "No records match this report",
                "There is nothing to list for this report and period.");
        pager.reset();
        pager.setTotal(doc.rowCount());
        showPage();

        note.setText(doc.note());
        setVisible(note, !doc.note().isBlank());
        setVisible(result, true);
    }

    /** The report is already complete in memory; the table only shows one page of it at a time. */
    private void showPage() {
        if (current == null) return;
        int offset = pager.getOffset();
        List<List<String>> rows = current.rows();
        int end = Math.min(rows.size(), offset + PAGE_SIZE);
        table.showItems(offset >= end ? List.of() : rows.subList(offset, end));
    }

    // ------------------------------------------------------------------ saving

    private void save(Format format) {
        ReportDocument doc = current;
        if (doc == null || busy) return;
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Save report as " + format.label());
        chooser.setInitialFileName(service.suggestedFileName(doc, format));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(format.label() + " file (*." + format.extension() + ")",
                "*." + format.extension()));
        Path folder = service.defaultFolder(session);
        if (folder != null && folder.toFile().isDirectory()) chooser.setInitialDirectory(folder.toFile());
        File file = chooser.showSaveDialog(window());
        if (file == null) return;

        setBusy(true);
        Task<Path> task = new Task<>() {
            @Override protected Path call() {
                return service.export(session, doc, format, file.toPath());
            }
        };
        task.setOnSucceeded(e -> {
            setBusy(false);
            Toasts.success("Report saved: " + task.getValue().getFileName());
        });
        task.setOnFailed(e -> {
            setBusy(false);
            log.warn("Report export failed: {}", task.getException().toString());
            AppDialog.message(window(), "Could not save the report", GlobalExceptionHandler.userMessage(task.getException()));
        });
        start(task, "export-report");
    }

    // ------------------------------------------------------------------ small helpers

    private void setBusy(boolean value) {
        busy = value;
        generate.setDisable(value);
        savePdf.setDisable(value);
        saveCsv.setDisable(value);
    }

    private void showProblem(String text) {
        problem.setText(text);
        setVisible(problem, true);
    }

    private static void hide(Node node) {
        setVisible(node, false);
    }

    private static void setVisible(Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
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
