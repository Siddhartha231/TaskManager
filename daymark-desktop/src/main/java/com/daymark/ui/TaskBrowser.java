package com.daymark.ui;

import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.io.CsvTasks;
import com.daymark.io.IcsExporter;
import com.daymark.service.TaskService;
import com.daymark.persistence.SQLiteOutboxStore.Issue;
import com.daymark.sync.SyncStatus;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class TaskBrowser extends BorderPane {

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("MM/dd/uuuu");

    // marks a locally generated next occurrence awaiting server confirmation
    private static final String PROVISIONAL_MARKER = " \u23f3";

    private final TaskService service;
    private final AccountController accountController;
    private final WorkspaceGuard guard = new WorkspaceGuard();

    private final TableView<Task> table = new TableView<>();
    private final ObservableList<Task> allTasks = FXCollections.observableArrayList();
    private Set<Integer> provisionalIds = Set.of();

    private final ComboBox<String> viewBox = new ComboBox<>();
    private final ComboBox<String> priorityBox = new ComboBox<>();
    private final TextField searchField = new TextField();
    private final TextField quickAddField = new TextField();

    private final Button doneButton = new Button("Mark Done");

    // bottom right: says what just happened, with an Undo button after a delete
    private final Label statusLabel = new Label();
    private final Label syncStatusLabel = new Label();
    // which time zone decides "today" on this device
    private final Label timeZoneLabel = new Label();
    private final Button syncDetailsButton = new Button("Sync Details");
    private final Supplier<List<Issue>> syncIssues;
    private String pullIssue = "";
    private final Button importDetailsButton = new Button("Import Details");
    private final Button undoButton = new Button("Undo");

    public TaskBrowser(TaskService service) {
        this(service, null);
    }

    public TaskBrowser(TaskService service, AccountController accountController) {
        this(service, accountController, List::of);
    }

    TaskBrowser(TaskService service, AccountController accountController, Supplier<List<Issue>> syncIssues) {
        this.syncIssues = syncIssues;
        this.service = service;
        this.accountController = accountController;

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
        syncStatusLabel.setId("syncStatusLabel");
        syncStatusLabel.getStyleClass().add("status-label");
        syncDetailsButton.setId("syncDetailsButton");
        syncDetailsButton.setVisible(false);
        syncDetailsButton.managedProperty().bind(syncDetailsButton.visibleProperty());
        syncDetailsButton.setOnAction(event -> showSyncDetails());
        timeZoneLabel.setId("timeZoneLabel");
        timeZoneLabel.getStyleClass().add("status-label");
        timeZoneLabel.setTooltip(new Tooltip("Decides which day is today. Change it in View > Time Zone..."));
        updateTimeZoneLabel();

        setTop(buildTopBar());
        setCenter(buildTable());
        setBottom(buildButtonBar());

        // light or dark, whichever was used last time
        Theme.apply(this);

        loadTasks();
    }

    /** Invalidates this workspace view and closes any owned dialogs after sign-out or account switch. */
    public void close() {
        guard.close();
        importDetailsButton.setOnAction(null);
        syncDetailsButton.setOnAction(null);
        syncDetailsButton.setVisible(false);
        importDetailsButton.setVisible(false);
        undoButton.setVisible(false);
        allTasks.clear();
    }

    public boolean isClosed() {
        return guard.isClosed();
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
                menuItem("Time Zone...", null, this::chooseTimeZone),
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
        titleCol.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String text, boolean empty) {
                super.updateItem(text, empty);
                TableRow<?> row = getTableRow();
                Object item = row == null ? null : row.getItem();
                if (empty || text == null || !(item instanceof Task task) || !provisionalIds.contains(task.id())) {
                    setText(text);
                    setTooltip(null);
                    return;
                }
                setText(text + PROVISIONAL_MARKER);
                setTooltip(new Tooltip("Next occurrence; the server will confirm its date"));
            }
        });
        titleCol.setPrefWidth(300);

        TableColumn<Task, String> dueCol = new TableColumn<>("Due Date");
        dueCol.setCellValueFactory(data -> {
            LocalDate due = data.getValue().dueDate();
            return new SimpleStringProperty(due == null ? "" : DATE_FORMAT.format(due));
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
                if (task != null && !empty && task.isOverdue(service.today())) {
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

        HBox bar = new HBox(10, addButton, editButton, doneButton, deleteButton, spacer, statusLabel,
                importDetailsButton, undoButton, syncStatusLabel, syncDetailsButton, timeZoneLabel);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(10, 15, 15, 15));
        return bar;
    }

    void updateSyncStatus(SyncStatus status) {
        if (guard.isClosed()) return;
        syncStatusLabel.setText(status.label());
        pullIssue = status.pullIssueDescription();
        syncDetailsButton.setVisible(status.hasIssues());
    }

    void reloadFromStorage() { loadTasks(); }

    private void showSyncDetails() {
        if (guard.isClosed()) return;
        String rows;
        try {
            rows = syncIssues.get().stream().map(issue ->
                    "#" + issue.sequence() + "  " + (issue.title() == null || issue.title().isBlank()
                            ? issue.taskUuid().toString() : issue.title() + " (" + issue.taskUuid() + ")")
                            + "  " + issue.method() + "  " + issue.state() + "  " + issue.errorCode()
                            + ("blocked".equals(issue.state()) ? " — Waiting on an earlier failed change." : " — The server could not accept this change."))
                    .collect(Collectors.joining("\n"));
        } catch (IllegalStateException ex) {
            showError("Could not load sync details.");
            return;
        }
        String description = rows;
        if (!pullIssue.isEmpty()) {
            description = rows.isEmpty() ? pullIssue : pullIssue + "\n\n" + rows;
        }
        TextArea details = new TextArea(description);
        details.setId("syncDetails");
        details.setEditable(false);
        details.setWrapText(true);
        details.setPrefRowCount(8);
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Sync Details");
        alert.setHeaderText("Changes requiring attention");
        alert.getDialogPane().setContent(details);
        showOwnedDialog(alert);
    }

    // reload everything from the db after every change, simpler than keeping the list in sync
    private void loadTasks() {
        if (guard.isClosed()) {
            return;
        }
        try {
            allTasks.setAll(service.getAllTasks());
            provisionalIds = service.provisionalTaskIds();
        } catch (IllegalStateException ex) {
            allTasks.clear();
            provisionalIds = Set.of();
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
                if (task.done() || task.dueDate() == null || task.dueDate().isAfter(service.today())) {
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
        if (guard.isClosed()) {
            return;
        }
        String text = quickAddField.getText();
        if (text.trim().isEmpty()) {
            return;
        }
        try {
            Task parsed = service.parseQuickAdd(text);
            if (service.isBeforeToday(parsed.dueDate()) && !confirmPastDate(parsed.dueDate())) {
                // keep the text so the user can fix the date and press Enter again
                if (!guard.isClosed()) {
                    showStatus("Not added. Change the date and press Enter again.");
                    quickAddField.requestFocus();
                }
                return;
            }
            if (guard.isClosed()) {
                return;
            }
            Task created = service.createParsed(parsed);
            quickAddField.clear();
            showStatus("Added \"" + created.title() + "\"");
        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
        loadTasks();
    }

    private boolean confirmPastDate(LocalDate dueDate) {
        return PastDateQuestion.confirmed(showOwnedDialog(PastDateQuestion.dialog(dueDate)));
    }

    private void updateTimeZoneLabel() {
        ZoneId chosen = TimeZonePreference.chosenZone();
        timeZoneLabel.setText("Time zone: " + service.zone().getId() + (chosen == null ? " (system)" : ""));
    }

    /** View > Time Zone...: a per-device choice of which zone decides today (issue #29). */
    private void chooseTimeZone() {
        if (guard.isClosed()) {
            return;
        }
        String systemChoice = "System default (" + ZoneId.systemDefault().getId() + ")";
        ComboBox<String> zoneBox = new ComboBox<>();
        zoneBox.setId("timeZoneBox");
        zoneBox.getItems().add(systemChoice);
        zoneBox.getItems().addAll(ZoneId.getAvailableZoneIds().stream().sorted().toList());
        ZoneId chosen = TimeZonePreference.chosenZone();
        zoneBox.setValue(chosen == null ? systemChoice : chosen.getId());
        zoneBox.setVisibleRowCount(15);

        Label explanation = new Label("The time zone decides which day is today on this computer: the Today view, "
                + "overdue tasks, quick-add dates like \"fri\", and the next date of a repeating task. "
                + "Due dates you already saved never change.");
        explanation.setWrapText(true);
        explanation.setMaxWidth(380);

        Dialog<String> dialog = new Dialog<>();
        dialog.setTitle("Time Zone");
        dialog.setHeaderText("Choose the time zone for this computer");
        dialog.getDialogPane().setId("timeZoneDialog");
        dialog.getDialogPane().setContent(new VBox(10, explanation, zoneBox));
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.setResultConverter(button -> button == ButtonType.OK ? zoneBox.getValue() : null);

        Optional<String> result = showOwnedDialog(dialog);
        if (guard.isClosed() || result.isEmpty()) {
            return;
        }
        ZoneId zone = result.get().equals(systemChoice) ? null : ZoneId.of(result.get());
        TimeZonePreference.setChosenZone(zone);
        service.setZone(zone == null ? ZoneId.systemDefault() : zone);
        updateTimeZoneLabel();
        refreshTable();
        table.refresh();
        showStatus("Time zone set to " + service.zone().getId());
    }

    private void addTask() {
        if (guard.isClosed()) {
            return;
        }
        Optional<Task> result = showOwnedDialog(new TaskEditor(null, service::today));
        if (!guard.isClosed() && result.isPresent()) {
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
        if (guard.isClosed()) {
            return;
        }
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        Optional<Task> result = showOwnedDialog(new TaskEditor(selected, service::today));
        if (!guard.isClosed() && result.isPresent()) {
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
        if (guard.isClosed()) {
            return;
        }
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        try {
            if (selected.done()) {
                service.markUndone(selected.id());
            } else {
                service.markDone(selected.id());
                showStatus("Done locally. Completion queued for sync.");
            }
        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
        loadTasks();
    }

    private void deleteTask() {
        if (guard.isClosed()) {
            return;
        }
        Task selected = table.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return;
        }
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION);
        confirm.setTitle("Delete Task");
        confirm.setHeaderText("Delete \"" + selected.title() + "\"?");
        Optional<ButtonType> result = showOwnedDialog(confirm);
        if (!guard.isClosed() && result.isPresent() && result.get() == ButtonType.OK) {
            try {
                boolean deleted = service.deleteTask(selected.id());
                loadTasks();
                showStatus(deleted ? "Deleted \"" + selected.title() + "\""
                        : "\"" + selected.title() + "\" was already deleted.");
                undoButton.setVisible(service.canUndoDelete());
            } catch (IllegalStateException ex) {
                showError("The task database is unavailable. " + ex.getMessage());
            }
        }
    }

    private void undoDelete() {
        if (guard.isClosed()) {
            return;
        }
        try {
            Task restored = service.undoDelete();
            if (restored == null) {
                return;
            }
            loadTasks();
            showStatus("Restored \"" + restored.title() + "\"");
        } catch (IllegalArgumentException ex) {
            showError("This task cannot be restored. " + ex.getMessage());
        } catch (IllegalStateException ex) {
            showError("The task database is unavailable. " + ex.getMessage());
        }
    }

    // ---- import / export ----
    // The choose... methods just ask for a file. The methods that take a File do the
    // work, which keeps them testable without a file dialog.

    private void chooseImportCsv() {
        if (guard.isClosed()) {
            return;
        }
        Scene scene = getScene();
        if (scene == null || scene.getWindow() == null) {
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Import tasks from CSV");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV files", "*.csv"));
        File file = chooser.showOpenDialog(scene.getWindow());
        // Sign-out can close this workspace while the chooser is open.
        if (file != null && !guard.isClosed() && getScene() == scene) {
            importCsv(file);
        }
    }

    private void chooseExportCsv() {
        if (guard.isClosed()) {
            return;
        }
        Scene scene = getScene();
        if (scene == null || scene.getWindow() == null) {
            return;
        }
        File file = chooseSaveFile(scene, "Export tasks to CSV", "daymark-tasks.csv", "CSV files", "*.csv");
        if (file != null && !guard.isClosed() && getScene() == scene) {
            exportCsv(file);
        }
    }

    private void chooseExportIcs() {
        if (guard.isClosed()) {
            return;
        }
        Scene scene = getScene();
        if (scene == null || scene.getWindow() == null) {
            return;
        }
        File file = chooseSaveFile(scene, "Export tasks to a calendar file", "daymark-tasks.ics", "Calendar files", "*.ics");
        if (file != null && !guard.isClosed() && getScene() == scene) {
            exportIcs(file);
        }
    }

    private File chooseSaveFile(Scene scene, String title, String fileName, String description, String extension) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        chooser.setInitialFileName(fileName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(description, extension));
        return chooser.showSaveDialog(scene.getWindow());
    }

    void importCsv(File file) {
        if (guard.isClosed()) {
            return;
        }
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
        if (guard.isClosed()) {
            return;
        }
        String rows = result.rejected().stream()
                .map(row -> "Row " + row.row() + " (\"" + row.title() + "\"): " + row.reason())
                .collect(Collectors.joining("\n"));
        TextArea details = new TextArea(rows);
        details.setId("importDetails");
        details.setEditable(false);
        details.setWrapText(true);
        details.setPrefRowCount(8);

        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("CSV Import Details");
        alert.setHeaderText("Skipped CSV rows");
        alert.getDialogPane().setContent(details);
        showOwnedDialog(alert);
    }

    void exportCsv(File file) {
        if (guard.isClosed()) {
            return;
        }
        try {
            Files.writeString(file.toPath(), CsvTasks.toCsv(allTasks), StandardCharsets.UTF_8);
            showStatus("Exported " + allTasks.size() + " tasks to " + file.getName());
        } catch (IOException ex) {
            showError("Could not write " + file.getName() + ": " + ex.getMessage());
        }
    }

    void exportIcs(File file) {
        if (guard.isClosed()) {
            return;
        }
        try {
            IcsExporter.ExportResult result = IcsExporter.export(allTasks, Instant.now());
            Files.writeString(file.toPath(), result.content(), StandardCharsets.UTF_8);
            showStatus("Exported " + result.exported() + " unfinished tasks with due dates to " + file.getName());
        } catch (IOException ex) {
            showError("Could not write " + file.getName() + ": " + ex.getMessage());
        }
    }

    private void showShortcuts() {
        if (guard.isClosed()) {
            return;
        }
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
        showOwnedDialog(help);
    }

    // a new message replaces the old one, and only a delete shows the Undo button
    private void showStatus(String message) {
        statusLabel.setText(message);
        importDetailsButton.setVisible(false);
        importDetailsButton.setOnAction(null);
        undoButton.setVisible(false);
    }

    private void showError(String message) {
        if (guard.isClosed()) {
            return;
        }
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Error");
        alert.setHeaderText(null);
        alert.setContentText(message);
        showOwnedDialog(alert);
    }

    private <T> Optional<T> showOwnedDialog(Dialog<T> dialog) {
        if (guard.isClosed()) {
            return Optional.empty();
        }
        if (dialog.getOwner() == null && getScene() != null && getScene().getWindow() != null) {
            dialog.initOwner(getScene().getWindow());
        }
        Theme.apply(dialog);
        return guard.runDialog(dialog::showAndWait, () -> {
            if (dialog.isShowing()) {
                dialog.setResult(null);
                dialog.close();
            }
        });
    }

    /** Tracks whether this workspace view is active and closes owned dialogs on sign-out. */
    static final class WorkspaceGuard {
        private boolean closed;
        private final List<Runnable> closeHooks = new ArrayList<>();

        boolean isClosed() {
            return closed;
        }

        void close() {
            if (closed) {
                return;
            }
            closed = true;
            List<Runnable> hooks = new ArrayList<>(closeHooks);
            closeHooks.clear();
            for (Runnable hook : hooks) {
                hook.run();
            }
        }

        void registerCloseHook(Runnable hook) {
            if (closed) {
                hook.run();
                return;
            }
            closeHooks.add(hook);
        }

        void unregisterCloseHook(Runnable hook) {
            closeHooks.remove(hook);
        }

        <T> Optional<T> runDialog(Supplier<Optional<T>> showDialog, Runnable closeDialog) {
            if (closed) {
                return Optional.empty();
            }
            registerCloseHook(closeDialog);
            try {
                Optional<T> result = showDialog.get();
                return closed ? Optional.empty() : result;
            } finally {
                unregisterCloseHook(closeDialog);
            }
        }
    }
}
