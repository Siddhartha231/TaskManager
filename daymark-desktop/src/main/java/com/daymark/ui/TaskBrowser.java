package com.daymark.ui;

import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.io.CsvTasks;
import com.daymark.io.IcsExporter;
import com.daymark.service.TaskService;
import com.daymark.persistence.AccountWorkspaceService;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuBar;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.daymark.domain.TaskValidation.DUE_DATE_RANGE;
import static com.daymark.domain.TaskValidation.hasUnsupportedDueDate;

public class TaskBrowser extends BorderPane {

    // "uuuu" is the year as stored, so a legacy year 0 shows as 0000 rather than as 0001
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/uuuu");

    // marks a row whose stored due date is outside the shared range (see the cell factory below)
    private static final String UNSUPPORTED_DATE_MARKER = " \u26a0";

    private TaskService service;
    private final AccountController accountController;
    private AccountWorkspaceService workspace;
    private String accountDestination;
    private long accountWorkspaceId;

    private final TableView<Task> table = new TableView<>();
    private final ObservableList<Task> allTasks = FXCollections.observableArrayList();

    private final ComboBox<String> viewBox = new ComboBox<>();
    private final ComboBox<String> priorityBox = new ComboBox<>();
    private final TextField searchField = new TextField();
    private final TextField quickAddField = new TextField();

    private final Button doneButton = new Button("Mark Done");

    // bottom right: says what just happened, with an Undo button after a delete
    private final Label statusLabel = new Label();
    private final Button importDetailsButton = new Button("Import Details");
    private final Button undoButton = new Button("Undo");
    private final Button linkButton = new Button("Review device tasks");

    public TaskBrowser(TaskService service) {
        this(service, null);
    }

    public TaskBrowser(TaskService service, AccountController accountController) {
        this(service, accountController, null);
    }

    public TaskBrowser(TaskService service, AccountController accountController, AccountWorkspaceService workspace) {
        this.service = service;
        this.accountController = accountController;
        this.workspace = workspace;

        // ids so the UI tests can find things
        table.setId("taskTable");
        searchField.setId("searchField");
        viewBox.setId("viewBox");
        priorityBox.setId("priorityFilter");
        doneButton.setId("doneButton");
        quickAddField.setId("quickAddField");
        statusLabel.setId("statusLabel");
        statusLabel.getStyleClass().add("status-label");
        undoButton.setId("undoButton");
        linkButton.setOnAction(event -> reviewDeviceTasks());
        linkButton.setVisible(false);
        linkButton.managedProperty().bind(linkButton.visibleProperty());

        setTop(buildTopBar());
        setCenter(buildTable());
        setBottom(buildButtonBar());

        // light or dark, whichever was used last time
        Theme.apply(this);

        loadTasks();
    }

    public void useService(TaskService next) {
        service = next;
        if (!next.isLinkedWorkspace()) {
            workspace = null;
            accountDestination = null;
            accountWorkspaceId = 0;
        }
        table.getSelectionModel().clearSelection();
        allTasks.clear();
        undoButton.setVisible(false);
        statusLabel.setText("");
        importDetailsButton.setVisible(false);
        linkButton.setVisible(next.isLinkedWorkspace());
        loadTasks();
    }

    public void useAccountWorkspace(AccountWorkspaceService workspace, long accountId, String destination, TaskService next) {
        this.workspace = workspace;
        this.accountWorkspaceId = accountId;
        this.accountDestination = destination;
        useService(next);
    }

    public void reviewDeviceTasks() {
        TaskService captured = service;
        AccountWorkspaceService capturedWorkspace = workspace;
        long capturedAccountId = accountWorkspaceId;
        if (!captured.isLinkedWorkspace() || capturedWorkspace == null) return;
        try {
            List<AccountWorkspaceService.Candidate> candidates = capturedWorkspace.preview(capturedAccountId);
            Optional<InitialUploadPreview.Selection> selected = InitialUploadPreview.showAndWait(
                    getScene().getWindow(), accountDestination, candidates);
            if (service != captured || workspace != capturedWorkspace || selected.isEmpty()) return;
            InitialUploadPreview.Selection selection = selected.get();
            capturedWorkspace.link(capturedAccountId, selection.candidates(), selection.pairChoice());
            loadTasks();
            showStatus(selection.candidates().isEmpty() ? "No device tasks were selected"
                    : "Selected tasks were linked locally");
        } catch (IllegalStateException ex) {
            showError("Could not review or link tasks: " + ex.getMessage());
        }
    }

    private VBox buildTopBar() {
        Label title = new Label("Daymark");
        title.getStyleClass().add("app-title");

        viewBox.getItems().addAll("Today", "All Tasks", "Completed");
        viewBox.setValue("All Tasks");
        viewBox.setOnAction(e -> refreshTable());

        priorityBox.getItems().addAll("All", "Low", "Medium", "High");
        priorityBox.setValue("All");
        priorityBox.setOnAction(e -> refreshTable());

        quickAddField.setPromptText("Quick add - type something like \"essay due fri !high\" and press Enter");
        quickAddField.setOnAction(e -> quickAdd());
        quickAddField.getStyleClass().add("quick-add");

        searchField.setPromptText("Search...");
        searchField.setPrefWidth(200);
        searchField.textProperty().addListener((obs, oldVal, newVal) -> refreshTable());

        HBox filters = new HBox(10,
                new Label("View:"), viewBox,
                new Label("Priority:"), priorityBox,
                searchField);
        filters.setAlignment(Pos.CENTER_LEFT);

        // Escape in the search box clears it and goes back to the list
        searchField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                searchField.clear();
                table.requestFocus();
            }
        });

        VBox content = new VBox(10, title, quickAddField, filters);
        content.setPadding(new Insets(15, 15, 10, 15));
        return new VBox(buildMenuBar(), content);
    }

    // Every action is in a menu with its keyboard shortcut next to it.
    // SHORTCUT_DOWN means Ctrl on Windows/Linux and Cmd on a Mac.
    private MenuBar buildMenuBar() {
        Menu fileMenu = new Menu("File");
        fileMenu.getItems().addAll(
                menuItem("Import CSV...", shortcut(KeyCode.I), this::chooseImportCsv),
                menuItem("Export CSV...", shortcut(KeyCode.S), this::chooseExportCsv),
                menuItem("Export Calendar (.ics)...", shiftShortcut(KeyCode.S), this::chooseExportIcs));

        Menu taskMenu = new Menu("Task");
        MenuItem editItem = menuItem("Edit Task", shortcut(KeyCode.E), this::editTask);
        MenuItem doneItem = menuItem("Mark Done / Undone", shortcut(KeyCode.D), this::toggleDone);
        // no accelerator here on purpose: the Delete key is handled by the table (see buildTable),
        // otherwise pressing Delete while typing in a text box would delete a task
        MenuItem deleteItem = menuItem("Delete Task", null, this::deleteTask);
        editItem.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        doneItem.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        deleteItem.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        taskMenu.getItems().addAll(
                menuItem("New Task...", shortcut(KeyCode.N), this::addTask),
                menuItem("Quick Add", shortcut(KeyCode.L), quickAddField::requestFocus),
                new SeparatorMenuItem(),
                editItem, doneItem, deleteItem,
                menuItem("Undo Delete", shortcut(KeyCode.Z), this::undoDelete));

        CheckMenuItem darkModeItem = new CheckMenuItem("Dark Mode");
        darkModeItem.setId("darkModeItem");
        darkModeItem.setAccelerator(shiftShortcut(KeyCode.D));
        darkModeItem.setSelected(Theme.isDark());
        darkModeItem.setOnAction(e -> {
            Theme.setDark(darkModeItem.isSelected());
            Theme.apply(this);
        });

        Menu viewMenu = new Menu("View");
        viewMenu.getItems().addAll(
                menuItem("Search", shortcut(KeyCode.F), searchField::requestFocus),
                new SeparatorMenuItem(),
                menuItem("Today", shortcut(KeyCode.DIGIT1), () -> viewBox.setValue("Today")),
                menuItem("All Tasks", shortcut(KeyCode.DIGIT2), () -> viewBox.setValue("All Tasks")),
                menuItem("Completed", shortcut(KeyCode.DIGIT3), () -> viewBox.setValue("Completed")),
                new SeparatorMenuItem(),
                darkModeItem);

        Menu helpMenu = new Menu("Help");
        helpMenu.getItems().add(menuItem("Keyboard Shortcuts", new KeyCodeCombination(KeyCode.F1), this::showShortcuts));

        MenuBar bar = new MenuBar(fileMenu, taskMenu, viewMenu);
        if (accountController != null) {
            bar.getMenus().add(accountController.menu());
        }
        bar.getMenus().add(helpMenu);
        return bar;
    }

    private MenuItem menuItem(String text, KeyCombination keys, Runnable action) {
        MenuItem item = new MenuItem(text);
        if (keys != null) {
            item.setAccelerator(keys);
        }
        item.setOnAction(e -> action.run());
        return item;
    }

    private KeyCombination shortcut(KeyCode key) {
        return new KeyCodeCombination(key, KeyCombination.SHORTCUT_DOWN);
    }

    private KeyCombination shiftShortcut(KeyCode key) {
        return new KeyCodeCombination(key, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN);
    }

    private TableView<Task> buildTable() {
        TableColumn<Task, String> titleCol = new TableColumn<>("Title");
        titleCol.setCellValueFactory(data -> new SimpleStringProperty(data.getValue().title()));
        titleCol.setPrefWidth(300);

        TableColumn<Task, String> dueCol = new TableColumn<>("Due Date");
        dueCol.setCellValueFactory(data -> {
            LocalDate due = data.getValue().dueDate();
            return new SimpleStringProperty(due == null ? "" : DATE_FORMAT.format(due));
        });
        // a stored date outside the shared range can only come from a row written by an earlier
        // version. It is kept and shown as stored, with a marker so the user can find and fix it.
        dueCol.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String text, boolean empty) {
                super.updateItem(text, empty);
                TableRow<?> row = getTableRow();
                Object item = row == null ? null : row.getItem();
                if (empty || text == null || !(item instanceof Task task) || !hasUnsupportedDueDate(task)) {
                    setText(text);
                    setTooltip(null);
                    return;
                }
                setText(text + UNSUPPORTED_DATE_MARKER);
                setTooltip(new Tooltip("This due date is outside " + DUE_DATE_RANGE + ". Daymark keeps it as stored, "
                        + "but the task cannot be changed or synced until you edit it and change or clear the date."));
            }
        });
        dueCol.setPrefWidth(120);

        TableColumn<Task, String> priorityCol = new TableColumn<>("Priority");
        priorityCol.setCellValueFactory(data -> new SimpleStringProperty(data.getValue().priority().toString()));
        priorityCol.setPrefWidth(100);

        TableColumn<Task, String> doneCol = new TableColumn<>("Done");
        doneCol.setCellValueFactory(data -> new SimpleStringProperty(data.getValue().done() ? "✓" : ""));
        doneCol.setPrefWidth(70);

        TableColumn<Task, String> descCol = new TableColumn<>("Description");
        descCol.setCellValueFactory(data -> {
            String d = data.getValue().description();
            return new SimpleStringProperty(d == null ? "" : d);
        });
        descCol.setPrefWidth(180);

        TableColumn<Task, String> repeatsCol = new TableColumn<>("Repeats");
        repeatsCol.setCellValueFactory(data -> {
            Recurrence r = data.getValue().recurrence();
            return new SimpleStringProperty(r == Recurrence.NONE ? "" : r.toString());
        });
        repeatsCol.setPrefWidth(80);

        table.getColumns().addAll(titleCol, dueCol, priorityCol, repeatsCol, doneCol, descCol);
        table.setPlaceholder(new Label("No tasks"));

        // highlight overdue rows in red
        table.setRowFactory(tv -> new TableRow<Task>() {
            @Override
            protected void updateItem(Task task, boolean empty) {
                super.updateItem(task, empty);
                getStyleClass().remove("overdue");
                if (task != null && !empty && task.isOverdue()) {
                    getStyleClass().add("overdue");
                }
            }
        });

        // the done button label depends on which task is selected
        table.getSelectionModel().selectedItemProperty().addListener((obs, oldTask, newTask) -> {
            if (newTask != null && newTask.done()) {
                doneButton.setText("Mark Undone");
            } else {
                doneButton.setText("Mark Done");
            }
        });

        // keys that only make sense while the list has focus
        table.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.DELETE || e.getCode() == KeyCode.BACK_SPACE) {
                deleteTask();
            } else if (e.getCode() == KeyCode.ENTER) {
                editTask();
            } else if (e.getCode() == KeyCode.SPACE) {
                toggleDone();
            } else {
                return;
            }
            e.consume();
        });

        BorderPane.setMargin(table, new Insets(0, 15, 0, 15));
        return table;
    }

    private HBox buildButtonBar() {
        Button addButton = new Button("Add Task");
        addButton.getStyleClass().add("add-button");
        addButton.setOnAction(e -> addTask());

        Button editButton = new Button("Edit");
        editButton.setOnAction(e -> editTask());

        doneButton.setOnAction(e -> toggleDone());

        Button deleteButton = new Button("Delete");
        deleteButton.getStyleClass().add("delete-button");
        deleteButton.setOnAction(e -> deleteTask());

        // these only make sense when a row is selected
        editButton.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        doneButton.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());
        deleteButton.disableProperty().bind(table.getSelectionModel().selectedItemProperty().isNull());

        addButton.setTooltip(new Tooltip("Ctrl+N"));
        editButton.setTooltip(new Tooltip("Ctrl+E, or Enter in the list"));
        doneButton.setTooltip(new Tooltip("Ctrl+D, or Space in the list"));
        deleteButton.setTooltip(new Tooltip("Delete key in the list"));
        undoButton.setTooltip(new Tooltip("Ctrl+Z"));

        undoButton.setOnAction(e -> undoDelete());
        undoButton.setVisible(false);
        undoButton.managedProperty().bind(undoButton.visibleProperty());

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        importDetailsButton.setId("importDetailsButton");
        importDetailsButton.setVisible(false);
        importDetailsButton.managedProperty().bind(importDetailsButton.visibleProperty());

        HBox bar = new HBox(10, addButton, editButton, doneButton, deleteButton, spacer, statusLabel, linkButton,
                importDetailsButton, undoButton);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(10, 15, 15, 15));
        return bar;
    }

    // reload everything from the db after every change, simpler than keeping the list in sync
    private void loadTasks() {
        try {
            allTasks.setAll(service.getAllTasks());
        } catch (IllegalStateException ex) {
            allTasks.clear();
            showError("The task database is unavailable. " + ex.getMessage());
        }
        refreshTable();
    }

    private void refreshTable() {
        String view = viewBox.getValue();
        String priority = priorityBox.getValue();
        String search = searchField.getText().trim().toLowerCase();

        List<Task> visible = new ArrayList<>();
        for (Task task : allTasks) {
            if (view.equals("Today")) {
                if (task.done() || task.dueDate() == null || task.dueDate().isAfter(LocalDate.now())) {
                    continue;
                }
            } else if (view.equals("Completed")) {
                if (!task.done()) {
                    continue;
                }
            }

            if (!priority.equals("All") && !task.priority().toString().equals(priority)) {
                continue;
            }

            if (!search.isEmpty()) {
                boolean inTitle = task.title().toLowerCase().contains(search);
                boolean inDesc = task.description() != null
                        && task.description().toLowerCase().contains(search);
                if (!inTitle && !inDesc) {
                    continue;
                }
            }

            visible.add(task);
        }

        // tasks with a due date first, soonest at the top
        // TODO sort by priority too
        visible.sort((a, b) -> {
            if (a.dueDate() == null && b.dueDate() == null) {
                return 0;
            }
            if (a.dueDate() == null) {
                return 1;
            }
            if (b.dueDate() == null) {
                return -1;
            }
            return a.dueDate().compareTo(b.dueDate());
        });

        table.getItems().setAll(visible);
    }

    private void quickAdd() {
        TaskService captured = service;
        String text = quickAddField.getText();
        if (text.trim().isEmpty()) {
            return;
        }
        try {
            Task created = captured.quickAdd(text);
            quickAddField.clear();
            showStatus("Added \"" + created.title() + "\"");
        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
        loadTasks();
    }

    private void addTask() {
        TaskService captured = service;
        TaskEditor editor = new TaskEditor(null);
        Theme.apply(editor);
        Optional<Task> result = editor.showAndWait();
        if (service == captured && result.isPresent()) {
            Task t = result.get();
            try {
                service.createTask(t.title(), t.description(), t.dueDate(), t.priority(), t.recurrence());
            } catch (IllegalArgumentException ex) {
                showError(ex.getMessage());
            } catch (IllegalStateException ex) {
                showError("The task database is unavailable. " + ex.getMessage());
            }
            loadTasks();
        }
    }

    private void editTask() {
        TaskService captured = service;
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        TaskEditor editor = new TaskEditor(selected);
        Theme.apply(editor);
        Optional<Task> result = editor.showAndWait();
        if (service == captured && result.isPresent()) {
            try {
                service.updateTask(result.get());
            } catch (IllegalArgumentException ex) {
                showError(ex.getMessage());
            } catch (IllegalStateException ex) {
                showError("The task database is unavailable. " + ex.getMessage());
            }
            loadTasks();
        }
    }

    private void toggleDone() {
        TaskService captured = service;
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        try {
            if (selected.done()) {
                captured.markUndone(selected.id());
            } else {
                captured.markDone(selected.id());
                if (captured.isLinkedWorkspace()) {
                    String blocked = captured.uploadBlockReason(selected.id());
                    showStatus(blocked == null ? "Done locally. Completion queued for sync."
                            : "Done locally. Upload blocked. " + blocked);
                } else {
                    showStatus("Done");
                }
            }
        } catch (IllegalArgumentException ex) {
            // a stored date outside the shared range, or a completion whose next occurrence
            // would fall beyond 9999-12-31: explain and leave the task as it was
            showError(ex.getMessage());
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
        loadTasks();
    }

    private void deleteTask() {
        TaskService captured = service;
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Delete Task");
        confirm.setHeaderText("Delete \"" + selected.title() + "\"?");
        Theme.apply(confirm);
        Optional<ButtonType> result = confirm.showAndWait();
        if (service == captured && result.isPresent() && result.get() == ButtonType.OK) {
            try {
                captured.deleteTask(selected.id());
                loadTasks();
                showStatus("Deleted \"" + selected.title() + "\"");
                undoButton.setVisible(captured.canUndoDelete());
            } catch (IllegalStateException ex) {
                showError("The task database is unavailable. " + ex.getMessage());
            }
        }
    }

    private void undoDelete() {
        TaskService captured = service;
        try {
            Task restored = captured.undoDelete();
            if (restored == null) {
                return;
            }
            loadTasks();
            showStatus("Restored \"" + restored.title() + "\"");
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
    }

    // ---- import / export ----
    // The choose... methods just ask for a file. The methods that take a File do the
    // work, which keeps them testable without a file dialog.

    private void chooseImportCsv() {
        TaskService captured = service;
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Import tasks from CSV");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV files", "*.csv"));
        File file = chooser.showOpenDialog(getScene().getWindow());
        if (file != null && service == captured) {
            importCsv(file);
        }
    }

    private void chooseExportCsv() {
        TaskService captured = service;
        File file = chooseSaveFile("Export tasks to CSV", "daymark-tasks.csv", "CSV files", "*.csv");
        if (file != null && service == captured) {
            exportCsv(file);
        }
    }

    private void chooseExportIcs() {
        TaskService captured = service;
        File file = chooseSaveFile("Export tasks to a calendar file", "daymark-tasks.ics", "Calendar files", "*.ics");
        if (file != null && service == captured) {
            exportIcs(file);
        }
    }

    private File chooseSaveFile(String title, String fileName, String description, String extension) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.setInitialFileName(fileName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(description, extension));
        return chooser.showSaveDialog(getScene().getWindow());
    }

    void importCsv(File file) {
        try {
            List<Task> tasks = CsvTasks.fromCsv(Files.readString(file.toPath(), StandardCharsets.UTF_8));
            TaskService.ImportResult result = service.importTasks(tasks);
            loadTasks();
            String summary = "Imported " + result.imported() + " tasks";
            if (result.skipped() == 0) {
                showStatus(summary);
            } else {
                showStatus(summary + ", skipped " + result.skipped());
                importDetailsButton.setOnAction(event -> showImportDetails(result));
                importDetailsButton.setVisible(true);
            }
        } catch (IOException ex) {
            showError("Could not read " + file.getName() + ": " + ex.getMessage());
        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
        }
    }

    private void showImportDetails(TaskService.ImportResult result) {
        String rows = result.rejected().stream()
                .map(row -> "Row " + row.row() + " (\"" + row.title() + "\"): " + row.reason())
                .collect(Collectors.joining("\n"));
        TextArea details = new TextArea(rows);
        details.setId("importDetails");
        details.setEditable(false);
        details.setWrapText(true);
        details.setPrefRowCount(8);

        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.initOwner(getScene().getWindow());
        alert.setTitle("CSV Import Details");
        alert.setHeaderText("Skipped CSV rows");
        alert.getDialogPane().setContent(details);
        Theme.apply(alert);
        alert.showAndWait();
    }

    void exportCsv(File file) {
        try {
            Files.writeString(file.toPath(), CsvTasks.toCsv(allTasks), StandardCharsets.UTF_8);
            showStatus("Exported " + allTasks.size() + " tasks to " + file.getName());
        } catch (IOException ex) {
            showError("Could not write " + file.getName() + ": " + ex.getMessage());
        }
    }

    void exportIcs(File file) {
        try {
            IcsExporter.ExportResult result = IcsExporter.export(allTasks, Instant.now());
            Files.writeString(file.toPath(), result.content(), StandardCharsets.UTF_8);
            String summary = "Exported " + result.exported() + " unfinished tasks with due dates to " + file.getName();
            int skipped = result.skippedUnsupportedDates();
            if (skipped == 1) {
                summary += ". 1 task with a date calendars cannot represent was not exported.";
            } else if (skipped > 1) {
                summary += ". " + skipped + " tasks with dates calendars cannot represent were not exported.";
            }
            showStatus(summary);
            if (skipped > 0) {
                statusLabel.setTooltip(new Tooltip(summary));
            }
        } catch (IOException ex) {
            showError("Could not write " + file.getName() + ": " + ex.getMessage());
        }
    }

    private void showShortcuts() {
        Alert help = new Alert(Alert.AlertType.INFORMATION);
        help.setTitle("Keyboard Shortcuts");
        help.setHeaderText("Keyboard shortcuts");
        // two columns: the keys on the left, what they do on the right
        String[][] rows = {
                {"Ctrl+N", "New task"},
                {"Ctrl+L", "Quick add (type a task, press Enter)"},
                {"Ctrl+E", "Edit the selected task"},
                {"Ctrl+D", "Mark the selected task done / undone"},
                {"Ctrl+Z", "Undo the last delete"},
                {"Ctrl+F", "Search (Esc clears it)"},
                {"Ctrl+1 / 2 / 3", "Today / All Tasks / Completed"},
                {"Ctrl+Shift+D", "Dark mode on / off"},
                {"Ctrl+I", "Import CSV"},
                {"Ctrl+S", "Export CSV"},
                {"Ctrl+Shift+S", "Export calendar (.ics)"},
                {"F1", "This list"},
                {"", ""},
                {"In the task list:", ""},
                {"Up / Down", "Move between tasks"},
                {"Enter", "Edit"},
                {"Space", "Mark done / undone"},
                {"Delete", "Delete"},
                {"", ""},
                {"On a Mac use Cmd instead of Ctrl.", ""},
        };
        GridPane grid = new GridPane();
        grid.setHgap(24);
        grid.setVgap(5);
        grid.setPadding(new Insets(15));
        for (int row = 0; row < rows.length; row++) {
            Label keys = new Label(rows[row][0]);
            if (rows[row][1].isEmpty()) {
                // a note or heading, let it use the full width
                grid.add(keys, 0, row, 2, 1);
            } else {
                keys.getStyleClass().add("shortcut-keys");
                grid.add(keys, 0, row);
                grid.add(new Label(rows[row][1]), 1, row);
            }
        }
        help.getDialogPane().setContent(grid);
        Theme.apply(help);
        help.showAndWait();
    }

    // a new message replaces the old one, and only a delete shows the Undo button
    private void showStatus(String message) {
        statusLabel.setText(message);
        statusLabel.setTooltip(null);
        importDetailsButton.setVisible(false);
        importDetailsButton.setOnAction(null);
        undoButton.setVisible(false);
    }

    private void showError(String message) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Error");
        alert.setHeaderText(null);
        alert.setContentText(message);
        Theme.apply(alert);
        alert.showAndWait();
    }
}
