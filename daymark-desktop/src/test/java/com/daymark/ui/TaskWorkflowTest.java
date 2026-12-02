package com.daymark.ui;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.service.TaskService;
import com.daymark.sync.SyncStatus;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.testfx.api.FxRobot;
import org.testfx.framework.junit5.ApplicationExtension;
import org.testfx.framework.junit5.Start;
import org.testfx.util.WaitForAsyncUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives the real window the way a user would - clicking buttons and typing -
 * on top of the real service and an in-memory SQLite database. So each test
 * goes through every layer: UI -> service -> repository -> database.
 */
@ExtendWith(ApplicationExtension.class)
class TaskWorkflowTest {

    private DatabaseManager db;
    private TaskService service;
    private Stage stage;
    private TaskBrowser browser;
    private SQLiteOutboxStore outbox;
    private long accountId;

    @Start
    private void start(Stage stage) {
        db = new DatabaseManager(":memory:");
        accountId = new AccountWorkspaceService(db).openAccount(
                "https://daymark.example", new UUID(0, 1), "fixture");
        service = new TaskService(new SyncingTaskRepository(db, accountId));

        outbox = new SQLiteOutboxStore(db);
        browser = new TaskBrowser(service, null, () -> outbox.issues(accountId));
        Scene scene = new Scene(browser, 900, 600);
        scene.getStylesheets().add(getClass().getResource("/com/daymark/ui/daymark.css").toExternalForm());
        stage.setScene(scene);
        stage.show();
        stage.toFront();
        this.stage = stage;
    }

    // don't start clicking until the window is actually up and has focus,
    // otherwise the first click of a test can land before the window is ready
    @BeforeEach
    void waitForWindow() throws TimeoutException {
        WaitForAsyncUtils.waitFor(5, TimeUnit.SECONDS, () -> stage.isShowing() && stage.isFocused());
        WaitForAsyncUtils.waitForFxEvents();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void testAddTaskShowsUpInTable(FxRobot robot) {
        addTask(robot, "Finish lab 4");

        TableView<Task> table = table(robot);
        assertEquals(1, table.getItems().size());
        assertEquals("Finish lab 4", table.getItems().get(0).title());

        // and it really got saved, not just displayed
        assertEquals(1, service.getAllTasks().size());
    }

    @Test
    void testAddTaskWithEmptyTitleShowsError(FxRobot robot) {
        robot.clickOn("Add Task");
        waitFor(robot, "#titleField");
        clickDialogButton(robot, ButtonType.OK);

        // the error alert from the service's validation
        waitFor(robot, "Title cannot be empty");
        clickDialogButton(robot, ButtonType.OK);

        assertTrue(table(robot).getItems().isEmpty());
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testEditTaskChangesTitle(FxRobot robot) {
        addTask(robot, "Buy groceries");

        robot.clickOn("Buy groceries");
        robot.clickOn("Edit");
        DialogTarget titleField = waitFor(robot, "#titleField");
        robot.interact(((TextField) titleField.node())::clear);
        robot.clickOn(titleField.point()).write("Buy groceries and milk");
        clickDialogButton(robot, ButtonType.OK);

        assertEquals("Buy groceries and milk", table(robot).getItems().get(0).title());
        assertEquals("Buy groceries and milk", service.getAllTasks().get(0).title());
    }

    @Test
    void testMarkDoneAndUndone(FxRobot robot) {
        addTask(robot, "Study for midterm");

        robot.clickOn("Study for midterm");
        robot.clickOn("#doneButton");
        assertTrue(service.getAllTasks().get(0).done());

        // selecting a finished task flips the button label
        robot.clickOn("Study for midterm");
        assertEquals("Mark Undone", robot.lookup("#doneButton").queryAs(Button.class).getText());
        robot.clickOn("#doneButton");
        assertFalse(service.getAllTasks().get(0).done());
    }

    @Test
    void testDeleteTaskAfterConfirming(FxRobot robot) {
        addTask(robot, "Buy groceries");

        robot.clickOn("Buy groceries");
        robot.clickOn("Delete");
        clickDialogButton(robot, ButtonType.OK);

        assertTrue(table(robot).getItems().isEmpty());
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testCancelDeleteKeepsTask(FxRobot robot) {
        addTask(robot, "Buy groceries");

        robot.clickOn("Buy groceries");
        robot.clickOn("Delete");
        clickDialogButton(robot, ButtonType.CANCEL);

        assertEquals(1, table(robot).getItems().size());
    }

    @Test
    void testSearchFiltersTable(FxRobot robot) {
        addTask(robot, "Finish lab 4");
        addTask(robot, "Buy groceries");
        assertEquals(2, table(robot).getItems().size());

        robot.clickOn("#searchField").write("lab");

        assertEquals(1, table(robot).getItems().size());
        assertEquals("Finish lab 4", table(robot).getItems().get(0).title());
    }

    @Test
    void localActionKeepsSyncIssueVisible(FxRobot robot) {
        service.createTask("Conflicting task", null, null, Priority.MEDIUM);
        outbox.fail(outbox.peek(accountId), "task_exists");
        robot.interact(() -> browser.updateSyncStatus(new SyncStatus(SyncStatus.State.ATTENTION_NEEDED, 0, 1, 0)));
        robot.clickOn("#quickAddField").write("A local task").push(KeyCode.ENTER);
        Button details = robot.lookup("#syncDetailsButton").queryAs(Button.class);
        assertTrue(details.isVisible());
        assertEquals("Sync issue (1)", robot.lookup("#syncStatusLabel").queryAs(Label.class).getText());
        robot.clickOn(details);
        TextArea report = robot.lookup("#syncDetails").queryAs(TextArea.class);
        assertFalse(report.isEditable());
        assertTrue(report.getText().contains("Conflicting task"));
        assertTrue(report.getText().contains("task_exists"));
        clickDialogButton(robot, ButtonType.OK);
        assertEquals(new SQLiteOutboxStore.Counts(1, 1, 0), outbox.counts(accountId));
    }

    @Test
    void testQuickAddParsesTheLine(FxRobot robot) {
        robot.clickOn("#quickAddField").write("essay due fri !high");
        robot.push(KeyCode.ENTER);

        assertEquals(1, service.getAllTasks().size());
        Task task = service.getAllTasks().get(0);
        assertEquals("essay", task.title());
        assertEquals(LocalDate.now().with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY)), task.dueDate());
        assertEquals(Priority.HIGH, task.priority());

        // it shows up in the table and the box is ready for the next one
        assertEquals("essay", table(robot).getItems().get(0).title());
        assertEquals("", robot.lookup("#quickAddField").queryAs(TextField.class).getText());
    }

    @Test
    void testQuickAddWithOnlyKeywordsShowsError(FxRobot robot) {
        robot.clickOn("#quickAddField").write("due fri !high");
        robot.push(KeyCode.ENTER);

        waitFor(robot, "Title cannot be empty");
        clickDialogButton(robot, ButtonType.OK);
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testUndoButtonRestoresDeletedTask(FxRobot robot) {
        addTask(robot, "Buy groceries");
        Button undo = robot.lookup("#undoButton").queryAs(Button.class);
        assertFalse(undo.isVisible());

        robot.clickOn("Buy groceries");
        robot.clickOn("Delete");
        clickDialogButton(robot, ButtonType.OK);
        assertTrue(table(robot).getItems().isEmpty());
        assertTrue(undo.isVisible());

        robot.clickOn("#undoButton");

        assertEquals("Buy groceries", table(robot).getItems().get(0).title());
        assertEquals(1, service.getAllTasks().size());
        assertFalse(undo.isVisible());
    }

    @Test
    void testFinishingRepeatingTaskAddsTheNextOne(FxRobot robot) {
        robot.clickOn("#quickAddField").write("water plants every day");
        robot.push(KeyCode.ENTER);

        robot.clickOn("water plants");
        robot.clickOn("#doneButton");

        // the finished one plus a new one due tomorrow
        assertEquals(2, table(robot).getItems().size());
        Task next = service.getAllTasks().get(1);
        assertFalse(next.done());
        assertEquals(LocalDate.now().plusDays(1), next.dueDate());
    }

    // ---- due dates: the shared range, 0001-01-01 through 9999-12-31 ----

    @Test
    void testEditorKeepsTheDialogOpenWhenTheDueDateIsOutsideTheRange(FxRobot robot) {
        robot.clickOn("Add Task");
        robot.clickOn(waitFor(robot, "#titleField").point()).write("Beyond the calendar");
        DatePicker picker = robot.lookup("#dueDatePicker").queryAs(DatePicker.class);
        robot.interact(() -> picker.setValue(LocalDate.of(10000, 1, 1)));
        clickDialogButton(robot, ButtonType.OK);

        // the dialog stays open, explains, and nothing is saved
        Label error = (Label) waitFor(robot, "#dueDateError").node();
        assertTrue(error.isVisible());
        assertTrue(error.getText().contains(TaskValidation.DUE_DATE_RANGE), error.getText());
        assertTrue(service.getAllTasks().isEmpty());

        // fixing the date in the same form saves it
        robot.interact(() -> picker.setValue(LocalDate.of(9999, 12, 31)));
        clickDialogButton(robot, ButtonType.OK);

        assertEquals(1, service.getAllTasks().size());
        assertEquals("Beyond the calendar", service.getAllTasks().get(0).title());
        assertEquals(LocalDate.of(9999, 12, 31), service.getAllTasks().get(0).dueDate());
    }

    @Test
    void testEditorAcceptsTheFirstDayOfTheRange(FxRobot robot) {
        robot.clickOn("Add Task");
        robot.clickOn(waitFor(robot, "#titleField").point()).write("First day");
        DatePicker picker = robot.lookup("#dueDatePicker").queryAs(DatePicker.class);
        robot.interact(() -> picker.setValue(LocalDate.of(1, 1, 1)));
        clickDialogButton(robot, ButtonType.OK);
        // a date before today asks first (issue #29)
        clickDialogButton(robot, PastDateQuestion.SAVE_PAST_TASK);

        assertEquals(1, service.getAllTasks().size());
        assertEquals(LocalDate.of(1, 1, 1), service.getAllTasks().get(0).dueDate());
    }

    @Test
    void testInvalidTypedDateStaysVisibleAndPreventsSaving(FxRobot robot) {
        robot.clickOn("Add Task");
        robot.clickOn(waitFor(robot, "#titleField").point()).write("Check typed date");
        DatePicker picker = robot.lookup("#dueDatePicker").queryAs(DatePicker.class);
        robot.interact(() -> {
            picker.requestFocus();
            picker.getEditor().setText("not a date");
        });
        robot.push(KeyCode.ENTER);
        robot.clickOn(waitFor(robot, "#titleField").point());
        clickDialogButton(robot, ButtonType.OK);

        Label error = (Label) waitFor(robot, "#dueDateError").node();
        assertTrue(error.getText().contains("Enter a valid due date"), error.getText());
        assertEquals("not a date", picker.getEditor().getText());
        assertTrue(service.getAllTasks().isEmpty());

        robot.interact(() -> picker.getEditor().clear());
        clickDialogButton(robot, ButtonType.OK);
        assertNull(service.getAllTasks().getFirst().dueDate());
    }

    @Test
    void testQuickAddWithADateOutsideTheRangeShowsTheMessageAndSavesNothing(FxRobot robot) {
        robot.clickOn("#quickAddField").write("essay due 0000-01-01");
        robot.push(KeyCode.ENTER);

        waitFor(robot, TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE);
        clickDialogButton(robot, ButtonType.OK);
        assertTrue(service.getAllTasks().isEmpty());
        // the line is still there to be corrected
        assertEquals("essay due 0000-01-01", robot.lookup("#quickAddField").queryAs(TextField.class).getText());
    }

    // ---- past due dates and the device time zone (issue #29) ----

    @Test
    void testQuickAddWithAPastDateAsksAndNoKeepsTheText(FxRobot robot) {
        robot.clickOn("#quickAddField").write("essay due 2020-01-15");
        robot.push(KeyCode.ENTER);

        waitFor(robot, "#pastDateDialog");
        clickDialogButton(robot, PastDateQuestion.CHANGE_DATE);
        assertTrue(service.getAllTasks().isEmpty());
        assertEquals("essay due 2020-01-15", robot.lookup("#quickAddField").queryAs(TextField.class).getText());

        // pressing Enter again and saying yes saves it with the past date
        robot.clickOn("#quickAddField").push(KeyCode.ENTER);
        clickDialogButton(robot, PastDateQuestion.SAVE_PAST_TASK);
        assertEquals(1, service.getAllTasks().size());
        assertEquals(LocalDate.of(2020, 1, 15), service.getAllTasks().get(0).dueDate());
        assertEquals("", robot.lookup("#quickAddField").queryAs(TextField.class).getText());
    }

    @Test
    void testEditorAsksAboutAPastDateAndNoKeepsTheDialogOpen(FxRobot robot) {
        LocalDate past = LocalDate.now().minusDays(3);
        robot.clickOn("Add Task");
        robot.clickOn(waitFor(robot, "#titleField").point()).write("Forgot to add this");
        DatePicker picker = robot.lookup("#dueDatePicker").queryAs(DatePicker.class);
        robot.interact(() -> picker.setValue(past));
        clickDialogButton(robot, ButtonType.OK);

        waitFor(robot, "#pastDateDialog");
        clickDialogButton(robot, PastDateQuestion.CHANGE_DATE);
        Label error = (Label) waitFor(robot, "#dueDateError").node();
        assertTrue(error.getText().contains("Change the due date"), error.getText());
        assertTrue(service.getAllTasks().isEmpty());

        clickDialogButton(robot, ButtonType.OK);
        clickDialogButton(robot, PastDateQuestion.SAVE_PAST_TASK);
        assertEquals(1, service.getAllTasks().size());
        assertEquals(past, service.getAllTasks().get(0).dueDate());
    }

    @Test
    void testEditingAnOverdueTaskWithoutChangingTheDateDoesNotAsk(FxRobot robot) {
        robot.interact(() -> {
            service.createTask("Overdue essay", null, LocalDate.now().minusDays(5), Priority.MEDIUM);
            browser.reloadFromStorage();
        });

        robot.clickOn("Overdue essay");
        robot.clickOn("Edit");
        DialogTarget titleField = waitFor(robot, "#titleField");
        robot.interact(((TextField) titleField.node())::clear);
        robot.clickOn(titleField.point()).write("Overdue essay draft");
        clickDialogButton(robot, ButtonType.OK);

        WaitForAsyncUtils.waitForFxEvents();
        assertEquals("Overdue essay draft", service.getAllTasks().get(0).title());
    }

    @Test
    void testTimeZonePickerChangesTodayForThisDevice(FxRobot robot) {
        java.time.ZoneId before = TimeZonePreference.chosenZone();
        try {
            robot.clickOn("View").clickOn("Time Zone...");
            DialogTarget box = waitFor(robot, "#timeZoneBox");
            @SuppressWarnings("unchecked")
            ComboBox<String> zones = (ComboBox<String>) box.node();
            assertTrue(zones.getItems().get(0).startsWith("System default"), zones.getItems().get(0));
            assertTrue(zones.getItems().contains("Pacific/Kiritimati"));
            robot.interact(() -> zones.setValue("Pacific/Kiritimati"));
            clickDialogButton(robot, ButtonType.OK);

            WaitForAsyncUtils.waitForFxEvents();
            assertEquals(java.time.ZoneId.of("Pacific/Kiritimati"), service.zone());
            assertEquals(java.time.ZoneId.of("Pacific/Kiritimati"), TimeZonePreference.chosenZone());
            assertEquals("Time zone: Pacific/Kiritimati",
                    robot.lookup("#timeZoneLabel").queryAs(Label.class).getText());
            assertEquals(LocalDate.now(java.time.ZoneId.of("Pacific/Kiritimati")), service.today());

            // back to the system zone
            robot.clickOn("View").clickOn("Time Zone...");
            DialogTarget again = waitFor(robot, "#timeZoneBox");
            @SuppressWarnings("unchecked")
            ComboBox<String> zonesAgain = (ComboBox<String>) again.node();
            robot.interact(() -> zonesAgain.setValue(zonesAgain.getItems().get(0)));
            clickDialogButton(robot, ButtonType.OK);
            WaitForAsyncUtils.waitForFxEvents();
            assertNull(TimeZonePreference.chosenZone());
            assertEquals(java.time.ZoneId.systemDefault(), service.zone());
            assertTrue(robot.lookup("#timeZoneLabel").queryAs(Label.class).getText().endsWith("(system)"));
        } finally {
            // this is a real per-user preference, so leave it as it was
            TimeZonePreference.setChosenZone(before);
        }
    }

    // ---- keyboard shortcuts ----

    @Test
    void testCtrlNOpensNewTaskDialog(FxRobot robot) {
        robot.clickOn("#taskTable");
        robot.push(KeyCode.CONTROL, KeyCode.N);
        robot.clickOn(waitFor(robot, "#titleField").point()).write("Finish lab 4");
        robot.push(KeyCode.ENTER);

        assertEquals("Finish lab 4", table(robot).getItems().get(0).title());
    }

    @Test
    void testKeysOnTheSelectedTask(FxRobot robot) {
        addTask(robot, "Study for midterm");
        robot.clickOn("Study for midterm");

        // Ctrl+D marks it done
        robot.push(KeyCode.CONTROL, KeyCode.D);
        assertTrue(service.getAllTasks().get(0).done());

        // Space toggles it back
        robot.clickOn("Study for midterm");
        robot.push(KeyCode.SPACE);
        assertFalse(service.getAllTasks().get(0).done());

        // Enter opens the editor
        robot.clickOn("Study for midterm");
        robot.push(KeyCode.ENTER);
        waitFor(robot, "#titleField");
        clickDialogButton(robot, ButtonType.CANCEL);

        // Ctrl+E does too
        robot.clickOn("Study for midterm");
        robot.push(KeyCode.CONTROL, KeyCode.E);
        waitFor(robot, "#titleField");
        clickDialogButton(robot, ButtonType.CANCEL);

        // Delete asks first, then Ctrl+Z brings it back
        robot.clickOn("Study for midterm");
        robot.push(KeyCode.DELETE);
        clickDialogButton(robot, ButtonType.OK);
        assertTrue(service.getAllTasks().isEmpty());

        robot.clickOn("#taskTable");
        robot.push(KeyCode.CONTROL, KeyCode.Z);
        assertEquals(1, service.getAllTasks().size());
        assertEquals("Study for midterm", table(robot).getItems().get(0).title());
    }

    @Test
    void testDeleteKeyWhileTypingDoesNotDeleteATask(FxRobot robot) {
        addTask(robot, "Buy groceries");
        robot.clickOn("Buy groceries");

        robot.clickOn("#searchField").write("groc");
        robot.push(KeyCode.BACK_SPACE);
        robot.push(KeyCode.DELETE);

        assertEquals(1, service.getAllTasks().size());
        assertEquals("gro", robot.lookup("#searchField").queryAs(TextField.class).getText());
    }

    @Test
    void testFocusAndViewShortcuts(FxRobot robot) {
        addTask(robot, "Finish lab 4");
        robot.clickOn("#taskTable");

        robot.push(KeyCode.CONTROL, KeyCode.F);
        assertTrue(robot.lookup("#searchField").queryAs(TextField.class).isFocused());
        robot.write("zzz");
        assertTrue(table(robot).getItems().isEmpty());

        // Escape clears the search and goes back to the list
        robot.push(KeyCode.ESCAPE);
        assertEquals("", robot.lookup("#searchField").queryAs(TextField.class).getText());
        assertEquals(1, table(robot).getItems().size());

        robot.push(KeyCode.CONTROL, KeyCode.L);
        assertTrue(robot.lookup("#quickAddField").queryAs(TextField.class).isFocused());

        robot.clickOn("#taskTable");
        robot.push(KeyCode.CONTROL, KeyCode.DIGIT3);
        assertEquals("Completed", robot.lookup("#viewBox").queryAs(ComboBox.class).getValue());
        assertTrue(table(robot).getItems().isEmpty());
        robot.push(KeyCode.CONTROL, KeyCode.DIGIT2);
        assertEquals(1, table(robot).getItems().size());
    }

    @Test
    void testF1ShowsShortcutList(FxRobot robot) {
        robot.clickOn("#taskTable");
        robot.push(KeyCode.F1);
        waitFor(robot, "Keyboard shortcuts");
        clickDialogButton(robot, ButtonType.OK);
    }

    @Test
    void testDarkModeShortcutSwitchesTheme(FxRobot robot) {
        boolean before = Theme.isDark();
        try {
            robot.clickOn("#taskTable");
            robot.push(KeyCode.CONTROL, KeyCode.SHIFT, KeyCode.D);
            assertEquals(!before, browser.getStyleClass().contains("dark"));
            // the choice is saved for next time
            assertEquals(!before, Theme.isDark());

            // dialogs follow the theme too
            robot.clickOn("Add Task");
            waitFor(robot, "#titleField");
            assertEquals(!before, robot.lookup(".dialog-pane").query().getStyleClass().contains("dark"));
            clickDialogButton(robot, ButtonType.CANCEL);

            robot.clickOn("#taskTable");
            robot.push(KeyCode.CONTROL, KeyCode.SHIFT, KeyCode.D);
            assertEquals(before, browser.getStyleClass().contains("dark"));
        } finally {
            // don't leave the tester's own setting changed
            Theme.setDark(before);
        }
    }

    // ---- import / export ----
    // (calls the browser's methods directly because a test can't click through the
    // operating system's file dialog)

    @Test
    void testExportThenImportCsv(FxRobot robot, @TempDir Path folder) throws IOException {
        addTask(robot, "Finish lab 4");
        robot.clickOn("#quickAddField").write("pay rent due 12/1 every month !high");
        robot.push(KeyCode.ENTER);

        File file = folder.resolve("tasks.csv").toFile();
        robot.interact(() -> browser.exportCsv(file));
        assertTrue(Files.readString(file.toPath()).contains("pay rent"));

        // importing the same file again doubles the list
        robot.interact(() -> browser.importCsv(file));
        assertEquals(4, table(robot).getItems().size());
        assertEquals("Imported 2 tasks", robot.lookup("#statusLabel").queryAs(Label.class).getText());
        assertEquals(Recurrence.MONTHLY, service.getAllTasks().get(3).recurrence());
    }

    @Test
    void testImportFileWithoutTitleColumnShowsError(FxRobot robot, @TempDir Path folder) throws IOException {
        File file = folder.resolve("wrong.csv").toFile();
        Files.writeString(file.toPath(), "name,when\nFinish lab 4,friday\n");

        // runLater instead of interact: the error dialog blocks until it is closed
        Platform.runLater(() -> browser.importCsv(file));
        waitFor(robot, "The file needs a header row with a \"title\" column");
        clickDialogButton(robot, ButtonType.OK);
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testImportSkipsRowsWithDatesOutsideTheRangeAndReportsThem(FxRobot robot, @TempDir Path folder)
            throws IOException {
        File file = folder.resolve("dates.csv").toFile();
        Files.writeString(file.toPath(), "title,due_date\n"
                + "Finish lab 4,2026-03-14\n"
                + "Year zero,0000-02-29\n"
                + "Last day,9999-12-31\n"
                + "Signed year,+10000-01-01\n"
                + "Slash year zero,1/1/0000\n"
                + "Far future,10000-01-01\n");

        robot.interact(() -> browser.importCsv(file));

        assertEquals(List.of("Finish lab 4", "Last day"),
                service.getAllTasks().stream().map(Task::title).toList());
        String status = robot.lookup("#statusLabel").queryAs(Label.class).getText();
        assertEquals("Imported 2 tasks, skipped 4", status);

        robot.clickOn("#importDetailsButton");
        TextArea details = (TextArea) waitFor(robot, "#importDetails").node();
        String reason = TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE;
        assertEquals(List.of(
                "Row 2 (\"Year zero\"): " + reason,
                "Row 4 (\"Signed year\"): " + reason,
                "Row 5 (\"Slash year zero\"): " + reason,
                "Row 6 (\"Far future\"): " + reason), details.getText().lines().toList());
        clickDialogButton(robot, ButtonType.OK);
    }

    @Test
    void testExportCalendarFile(FxRobot robot, @TempDir Path folder) throws Exception {
        robot.clickOn("#quickAddField").write("essay due 2030-03-14 !high");
        robot.push(KeyCode.ENTER);
        addTask(robot, "No due date");

        File file = folder.resolve("tasks.ics").toFile();
        robot.interact(() -> browser.exportIcs(file));

        String ics = Files.readString(file.toPath());
        assertTrue(ics.contains("SUMMARY:essay"));
        assertTrue(ics.contains("DTSTART;VALUE=DATE:20300314"));
        assertFalse(ics.contains("No due date"));
        String status = robot.lookup("#statusLabel").queryAs(Label.class).getText();
        assertTrue(status.contains("Exported 1 unfinished tasks with due dates"), status);
    }

    private void addTask(FxRobot robot, String title) {
        robot.clickOn("Add Task");
        robot.clickOn(waitFor(robot, "#titleField").point()).write(title);
        clickDialogButton(robot, ButtonType.OK);
    }

    private void clickDialogButton(FxRobot robot, ButtonType type) {
        DialogTarget target = waitForDialogTarget(type.getText() + " button", dialog -> {
            Node button = dialog.lookupButton(type);
            return button != null && !button.isDisabled() ? button : null;
        });
        // Use the point we validated on the FX thread without a second text lookup.
        robot.clickOn(target.point());
    }

    private DialogTarget waitFor(FxRobot robot, String query) {
        return waitForDialogTarget(query, dialog -> robot.from(dialog).lookup(query).tryQuery().orElse(null));
    }

    private DialogTarget waitForDialogTarget(String description, Function<DialogPane, Node> findNode) {
        CompletableFuture<DialogTarget> ready = new CompletableFuture<>();
        AnimationTimer timer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                try {
                    DialogTarget target = findReadyDialogTarget(findNode);
                    if (target != null) {
                        stop();
                        ready.complete(target);
                    }
                } catch (RuntimeException e) {
                    stop();
                    ready.completeExceptionally(e);
                }
            }
        };

        // showAndWait runs a nested event loop. Observe its pulses without blocking the FX thread.
        Platform.runLater(timer::start);
        try {
            return ready.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return fail("Timed out waiting for " + description + " in the focused dialog", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted while waiting for " + description, e);
        } catch (ExecutionException e) {
            return fail("Could not check dialog readiness for " + description, e.getCause());
        } finally {
            Platform.runLater(timer::stop);
        }
    }

    private DialogTarget findReadyDialogTarget(Function<DialogPane, Node> findNode) {
        for (Window window : Window.getWindows()) {
            Scene scene = window.getScene();
            if (!window.isShowing() || !window.isFocused() || scene == null
                    || !(scene.getRoot() instanceof DialogPane dialog) || dialog.isNeedsLayout()) {
                continue;
            }

            Node node = findNode.apply(dialog);
            if (node == null || node.getScene() != scene) {
                continue;
            }
            for (Node ancestor = node; ancestor != null; ancestor = ancestor.getParent()) {
                if (!ancestor.isVisible()) {
                    return null;
                }
            }

            Bounds bounds = node.getBoundsInLocal();
            Point2D center = new Point2D(bounds.getCenterX(), bounds.getCenterY());
            Point2D inScene = node.localToScene(center);
            Point2D onScreen = node.localToScreen(center);
            if (bounds.getWidth() > 0 && bounds.getHeight() > 0
                    && inScene.getX() >= 0 && inScene.getX() < scene.getWidth()
                    && inScene.getY() >= 0 && inScene.getY() < scene.getHeight()
                    && onScreen != null
                    && !Screen.getScreensForRectangle(onScreen.getX(), onScreen.getY(), 1, 1).isEmpty()) {
                return new DialogTarget(node, onScreen);
            }
        }
        return null;
    }

    private record DialogTarget(Node node, Point2D point) { }

    @SuppressWarnings("unchecked")
    private TableView<Task> table(FxRobot robot) {
        return robot.lookup("#taskTable").queryAs(TableView.class);
    }
}
