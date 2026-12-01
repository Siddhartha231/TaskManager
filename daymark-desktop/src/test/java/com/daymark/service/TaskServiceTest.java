package com.daymark.service;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.InMemoryTaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TaskServiceTest {

    private InMemoryTaskRepository repository;
    private TaskService service;

    // Wednesday March 12 2025 - the service gets a clock stuck on this day, so tests
    // about "today" and "this Friday" give the same answer no matter when they run
    private static final LocalDate TODAY = LocalDate.of(2025, 3, 12);

    // the service only needs a TaskRepository, so these tests don't touch a database at all
    @BeforeEach
    void setUp() {
        repository = new InMemoryTaskRepository();
        service = new TaskService(repository, clockAt(TODAY));
    }

    // a repeating task at the end of the calendar: the due date it was given and how it repeats
    private record Occurrence(LocalDate dueDate, Recurrence recurrence) { }

    private static Clock clockAt(LocalDate date) {
        return Clock.fixed(date.atTime(10, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
    }

    @Test
    void testEmptyTitleThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.createTask("", null, null, Priority.LOW));
        assertThrows(IllegalArgumentException.class,
                () -> service.createTask("   ", null, null, Priority.LOW));
        assertThrows(IllegalArgumentException.class,
                () -> service.createTask(null, null, null, Priority.LOW));
    }

    @Test
    void testTitleTooLong() {
        String longTitle = "a".repeat(101);
        assertThrows(IllegalArgumentException.class,
                () -> service.createTask(longTitle, null, null, Priority.LOW));
    }

    @Test
    void testTitleTrimmed() {
        Task task = service.createTask("  Finish lab 4  ", "  notes  ", null, Priority.HIGH);
        assertEquals("Finish lab 4", task.title());
        assertEquals("notes", task.description());
    }

    @Test
    void testBlankDescriptionBecomesNull() {
        Task task = service.createTask("Buy groceries", "   ", null, Priority.LOW);
        assertNull(task.description());
    }

    // ---- due dates: the shared range from TaskValidation ----

    @Test
    void testDueDatesInsideTheSharedRangeAreStoredAsGiven() {
        for (LocalDate accepted : List.of(TaskValidation.MIN_DUE_DATE, LocalDate.of(4, 2, 29),
                LocalDate.of(2000, 2, 29), LocalDate.of(9996, 2, 29), TaskValidation.MAX_DUE_DATE)) {
            Task task = service.createTask("Dated", null, accepted, Priority.LOW);
            assertEquals(accepted, task.dueDate(), accepted.toString());
        }
        assertEquals(5, service.getAllTasks().size());
    }

    @Test
    void testNoDueDateStaysAllowed() {
        assertNull(service.createTask("Buy groceries", null, null, Priority.LOW).dueDate());
        assertNull(service.createTask("Buy groceries", null, null, Priority.LOW, Recurrence.DAILY).dueDate());
        assertEquals(2, service.getAllTasks().size());
    }

    @Test
    void testDueDatesOutsideTheSharedRangeAreRejectedAndNothingIsStored() {
        for (LocalDate rejected : List.of(LocalDate.of(0, 12, 31), LocalDate.of(0, 2, 29),
                LocalDate.of(10000, 1, 1), LocalDate.MAX)) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> service.createTask("Dated", null, rejected, Priority.LOW), rejected.toString());
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, ex.getMessage(), rejected.toString());
        }
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testQuickAddAcceptsTheBoundariesAndRefusesAnOutOfRangeTypedDate() {
        assertEquals(LocalDate.of(1, 1, 1), service.quickAdd("essay due 0001-01-01").dueDate());
        assertEquals(LocalDate.of(9999, 12, 31), service.quickAdd("essay due 9999-12-31").dueDate());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.quickAdd("essay due 0000-01-01 !high"));
        assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.quickAdd("essay due 10000-01-01"));
        // only the two good ones were saved
        assertEquals(2, service.getAllTasks().size());
    }

    @Test
    void testMarkDoneAndUndone() {
        Task task = service.createTask("Study for midterm", null, null, Priority.MEDIUM);
        assertFalse(task.done());

        service.markDone(task.id());
        assertTrue(service.getAllTasks().get(0).done());

        service.markUndone(task.id());
        assertFalse(service.getAllTasks().get(0).done());
    }

    @Test
    void testDelete() {
        Task task = service.createTask("Buy groceries", null, null, Priority.LOW);
        service.deleteTask(task.id());
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void testUpdateValidatesAndCleans() {
        Task task = service.createTask("Buy groceries", null, null, Priority.LOW);

        assertThrows(IllegalArgumentException.class,
                () -> service.updateTask(task.withTitle("   ")));
        // the failed update must not have changed what is stored
        assertEquals("Buy groceries", service.getAllTasks().get(0).title());

        service.updateTask(task.withTitle("  Buy groceries and milk  "));
        assertEquals("Buy groceries and milk", service.getAllTasks().get(0).title());
    }

    @Test
    void testUpdateAppliesTheSharedDueDateRange() {
        Task task = service.createTask("Buy groceries", null, null, Priority.LOW);

        for (LocalDate rejected : List.of(LocalDate.of(0, 1, 1), LocalDate.of(10000, 1, 1))) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> service.updateTask(task.withDueDate(rejected)), rejected.toString());
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, ex.getMessage());
        }
        // the failed updates left the stored row alone
        assertNull(service.getAllTasks().get(0).dueDate());

        Task lastDay = service.updateTask(task.withDueDate(LocalDate.of(9999, 12, 31)));
        assertEquals(LocalDate.of(9999, 12, 31), lastDay.dueDate());
        assertEquals(LocalDate.of(9999, 12, 31), service.getAllTasks().get(0).dueDate());
        // and clearing the date again is fine
        assertNull(service.updateTask(lastDay.withDueDate(null)).dueDate());
    }

    // A row written by an earlier version can still carry a date outside the shared range. The
    // service keeps it exactly as stored, but nothing new is written for it until the user
    // changes or clears the date - that is the explicit correction step.
    @Test
    void testLegacyRowIsKeptAsStoredButCannotBeChangedUntilItsDateIsFixed() {
        Task legacy = repository.insert(new Task(0, "Year zero", "stored before the rule", LocalDate.of(0, 2, 29),
                Priority.LOW, false, LocalDateTime.of(2024, 1, 1, 9, 0), Recurrence.DAILY));

        // reading it works and shows the stored date, nothing is rewritten or dropped
        assertEquals(LocalDate.of(0, 2, 29), service.getAllTasks().get(0).dueDate());
        assertEquals("Year zero", service.getAllTasks().get(0).title());

        // marking it done would write the row again, so it is refused and nothing changes
        IllegalArgumentException done = assertThrows(IllegalArgumentException.class,
                () -> service.markDone(legacy.id()));
        assertTrue(done.getMessage().contains("0000-02-29"), done.getMessage());
        assertTrue(done.getMessage().contains(TaskValidation.DUE_DATE_RANGE), done.getMessage());
        Task after = service.getAllTasks().get(0);
        assertFalse(after.done());
        assertEquals(LocalDate.of(0, 2, 29), after.dueDate());
        assertEquals(1, service.getAllTasks().size(), "no successor either");

        // so is an edit that keeps the stored date, even when only the title changed
        IllegalArgumentException edit = assertThrows(IllegalArgumentException.class,
                () -> service.updateTask(legacy.withTitle("Renamed")));
        assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, edit.getMessage());
        assertEquals("Year zero", service.getAllTasks().get(0).title());

        // deleting is still allowed, and undo puts the row back exactly as it was stored
        service.deleteTask(legacy.id());
        assertTrue(service.getAllTasks().isEmpty());
        Task restored = service.undoDelete();
        assertRestoredTask(legacy, restored);
        assertEquals(LocalDate.of(0, 2, 29), service.getAllTasks().get(0).dueDate());

        // the correction: change or clear the date, after which the task behaves normally
        Task corrected = service.updateTask(restored.withDueDate(LocalDate.of(2025, 3, 20)));
        assertEquals(LocalDate.of(2025, 3, 20), corrected.dueDate());
        service.markDone(corrected.id());
        List<Task> all = service.getAllTasks();
        assertEquals(2, all.size());
        assertTrue(all.get(0).done());
        assertEquals(LocalDate.of(2025, 3, 21), all.get(1).dueDate());
    }

    @Test
    void testMarkingADoneLegacyRowUndoneIsRefusedUntilItsDateIsFixed() {
        Task legacyDone = repository.insert(new Task(0, "Old done task", null, LocalDate.of(10000, 1, 1),
                Priority.LOW, true, LocalDateTime.of(2024, 1, 1, 9, 0), Recurrence.NONE));

        assertThrows(IllegalArgumentException.class, () -> service.markUndone(legacyDone.id()));
        assertTrue(service.getAllTasks().get(0).done());
        assertEquals(LocalDate.of(10000, 1, 1), service.getAllTasks().get(0).dueDate());

        service.updateTask(legacyDone.withDueDate(null));
        service.markUndone(legacyDone.id());
        assertFalse(service.getAllTasks().get(0).done());
    }

    // ---- recurring completion at the upper limit ----

    @Test
    void testFinishingRepeatingTaskCreatesTheNextOne() {
        Task rent = service.createTask("Pay rent", "landlord portal", LocalDate.of(2025, 3, 14),
                Priority.HIGH, Recurrence.MONTHLY);

        service.markDone(rent.id());

        List<Task> all = service.getAllTasks();
        assertEquals(2, all.size());
        assertTrue(all.get(0).done());

        Task next = all.get(1);
        assertFalse(next.done());
        assertEquals("Pay rent", next.title());
        assertEquals("landlord portal", next.description());
        assertEquals(LocalDate.of(2025, 4, 14), next.dueDate());
        assertEquals(Priority.HIGH, next.priority());
        assertEquals(Recurrence.MONTHLY, next.recurrence());
        assertEquals(SuccessorIds.forParent(rent.syncId()), next.syncId());
        assertTrue(service.isProvisional(next.id()));
        assertFalse(service.isProvisional(rent.id()));
    }

    @Test
    void testFinishingRepeatingTaskUsesUtcDateAndAtMostOnceEvenAfterDelete() {
        Clock nyClock = Clock.fixed(Instant.parse("2026-12-01T02:00:00Z"), ZoneId.of("America/New_York"));
        TaskService utcService = new TaskService(repository, nyClock);
        Task task = utcService.createTask("Water plants", null, LocalDate.of(2026, 11, 29),
                Priority.MEDIUM, Recurrence.DAILY);

        utcService.markDone(task.id());
        Task next = utcService.getAllTasks().get(1);
        assertEquals(SuccessorIds.forParent(task.syncId()), next.syncId());
        assertEquals(LocalDate.of(2026, 12, 1), next.dueDate());
        assertEquals(LocalDateTime.of(2026, 12, 1, 2, 0), next.createdAt());
        assertTrue(utcService.isProvisional(next.id()));

        utcService.deleteTask(next.id());
        utcService.markUndone(task.id());
        utcService.markDone(task.id());
        assertEquals(1, utcService.getAllTasks().size());

        Task restored = utcService.undoDelete();
        assertNotEquals(next.syncId(), restored.syncId());
        assertFalse(utcService.isProvisional(restored.id()));
    }

    @Test
    void testFinishingNormalTaskDoesNotCreateAnother() {
        Task task = service.createTask("Finish lab 4", null, LocalDate.of(2025, 3, 14), Priority.LOW);
        service.markDone(task.id());
        assertEquals(1, service.getAllTasks().size());
    }

    @Test
    void testMarkingDoneTwiceOnlyCreatesOneNextTask() {
        Task task = service.createTask("Water plants", null, TODAY, Priority.LOW, Recurrence.DAILY);
        service.markDone(task.id());
        service.markDone(task.id());
        assertEquals(2, service.getAllTasks().size());
    }

    @Test
    void testUpdateCannotCompleteARecurringTaskWhenItsSuccessorIsOutsideTheRange() {
        Task task = service.createTask("Last occurrence", null, LocalDate.of(9999, 12, 31),
                Priority.LOW, Recurrence.DAILY);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.updateTask(task.withTitle("Edited").withDone(true)));

        assertTrue(error.getMessage().contains("next occurrence outside " + TaskValidation.DUE_DATE_RANGE));
        assertEquals(List.of(task), service.getAllTasks());
    }

    @Test
    void testUpdateThatCompletesARecurringTaskCreatesOneSuccessorFromTheEditedTask() {
        Task task = service.createTask("Water plants", null, TODAY, Priority.LOW, Recurrence.DAILY);
        LocalDate editedDate = TODAY.plusDays(1);

        Task completed = service.updateTask(task.withTitle("  Water the herbs  ").withDueDate(editedDate).withDone(true));
        service.updateTask(completed.withTitle("Completed task edited again"));

        List<Task> all = service.getAllTasks();
        assertEquals(2, all.size());
        assertEquals(completed.withTitle("Completed task edited again"), all.get(0));
        Task successor = all.get(1);
        assertEquals("Water the herbs", successor.title());
        assertEquals(editedDate.plusDays(1), successor.dueDate());
        assertFalse(successor.done());
    }

    @Test
    void testFinishingATaskWhoseNextOccurrenceWouldPass9999IsRefusedAndLeavesItUndone() {
        LocalDate lastDay = LocalDate.of(9999, 12, 31);
        for (Occurrence occurrence : List.of(
                new Occurrence(lastDay, Recurrence.DAILY),
                new Occurrence(LocalDate.of(9999, 12, 25), Recurrence.WEEKLY),
                new Occurrence(LocalDate.of(9999, 12, 1), Recurrence.MONTHLY))) {
            TaskService endOfTime = new TaskService(new InMemoryTaskRepository(), clockAt(lastDay));
            Task task = endOfTime.createTask("Last occurrence", null, occurrence.dueDate(),
                    Priority.LOW, occurrence.recurrence());

            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> endOfTime.markDone(task.id()), occurrence.toString());

            assertTrue(ex.getMessage().contains("next occurrence outside " + TaskValidation.DUE_DATE_RANGE),
                    ex.getMessage());
            // the parent is still open with its date, and there is no successor
            List<Task> all = endOfTime.getAllTasks();
            assertEquals(1, all.size(), occurrence.toString());
            assertFalse(all.get(0).done());
            assertEquals(occurrence.dueDate(), all.get(0).dueDate());
        }
    }

    @Test
    void testFinishingALateOccurrenceStepsToTodayWhileThatIsStillInsideTheRange() {
        LocalDate lastDay = LocalDate.of(9999, 12, 31);
        TaskService endOfTime = new TaskService(new InMemoryTaskRepository(), clockAt(lastDay));
        Task late = endOfTime.createTask("Late", null, LocalDate.of(9999, 12, 1), Priority.LOW, Recurrence.DAILY);

        endOfTime.markDone(late.id());

        List<Task> all = endOfTime.getAllTasks();
        assertEquals(2, all.size());
        assertTrue(all.get(0).done());
        assertEquals(LocalDate.of(9999, 12, 31), all.get(1).dueDate());
        // that successor is the last one: finishing it would land in year 10000
        assertThrows(IllegalArgumentException.class, () -> endOfTime.markDone(all.get(1).id()));
        assertEquals(2, endOfTime.getAllTasks().size());
        assertFalse(endOfTime.getAllTasks().get(1).done());
    }

    @Test
    void testFinishingTheLastPossibleOccurrenceCreatesItsSuccessor() {
        LocalDate secondToLastDay = LocalDate.of(9999, 12, 30);
        TaskService endOfTime = new TaskService(new InMemoryTaskRepository(), clockAt(secondToLastDay));
        Task task = endOfTime.createTask("Almost last", null, secondToLastDay, Priority.LOW, Recurrence.DAILY);

        endOfTime.markDone(task.id());

        List<Task> all = endOfTime.getAllTasks();
        assertEquals(2, all.size());
        assertTrue(all.get(0).done());
        assertEquals(LocalDate.of(9999, 12, 31), all.get(1).dueDate());
        assertFalse(all.get(1).done());
        assertEquals(Recurrence.DAILY, all.get(1).recurrence());
    }

    // ---- undo ----

    @Test
    void testUndoDeleteBringsTheTaskBack() {
        Task task = service.createTask("Finish lab 4", "due friday", LocalDate.of(2025, 3, 14),
                Priority.HIGH, Recurrence.WEEKLY);
        assertFalse(service.canUndoDelete());

        service.deleteTask(task.id());
        assertTrue(service.getAllTasks().isEmpty());
        assertTrue(service.canUndoDelete());

        Task restored = service.undoDelete();

        assertEquals(1, service.getAllTasks().size());
        assertRestoredTask(task, restored);
        // and there is nothing left to undo
        assertFalse(service.canUndoDelete());
        assertNull(service.undoDelete());
        assertEquals(1, service.getAllTasks().size());
    }

    private static void assertRestoredTask(Task deleted, Task restored) {
        assertNotEquals(deleted.id(), restored.id());
        assertNotEquals(deleted.syncId(), restored.syncId());
        assertEquals(deleted.withId(restored.id()), new Task(restored.id(), restored.title(),
                restored.description(), restored.dueDate(), restored.priority(), restored.done(),
                restored.createdAt(), restored.recurrence(), deleted.syncId()));
    }

    @Test
    void testUndoOnlyRestoresTheMostRecentDelete() {
        Task first = service.createTask("Finish lab 4", null, null, Priority.LOW);
        Task second = service.createTask("Buy groceries", null, null, Priority.LOW);

        service.deleteTask(first.id());
        service.deleteTask(second.id());
        service.undoDelete();

        assertEquals(1, service.getAllTasks().size());
        assertEquals("Buy groceries", service.getAllTasks().get(0).title());
    }

    @Test
    void testDeletingTaskThatDoesNotExistLeavesNothingToUndo() {
        service.deleteTask(999);
        assertFalse(service.canUndoDelete());
    }

    // ---- import ----

    @Test
    void testImportSkipsTasksWithBadTitles() {
        List<Task> fromFile = List.of(
                new Task("  Finish lab 4  ", "  ", null, Priority.HIGH),
                new Task("   ", null, null, Priority.LOW),
                new Task("x".repeat(101), null, null, Priority.LOW),
                new Task("Buy groceries", null, null, Priority.LOW).withDone(true));

        TaskService.ImportResult result = service.importTasks(fromFile);

        assertEquals(2, result.imported());
        assertEquals(2, result.skipped());
        assertEquals(List.of(2, 3),
                result.rejected().stream().map(TaskService.ImportResult.RejectedRow::row).toList());
        assertEquals(List.of("Title cannot be empty", "Title is too long (max 100 characters)"),
                result.rejected().stream().map(TaskService.ImportResult.RejectedRow::reason).toList());
        List<Task> all = service.getAllTasks();
        assertEquals(2, all.size());
        assertEquals("Finish lab 4", all.get(0).title());
        assertNull(all.get(0).description());
        // a finished task stays finished
        assertTrue(all.get(1).done());
    }

    @Test
    void testImportSkipsRowsWithOutOfRangeDatesAndReportsWhichOnes() {
        List<Task> fromFile = List.of(
                new Task("Finish lab 4", null, LocalDate.of(1, 1, 1), Priority.HIGH),
                new Task("Year zero", "  notes  ", LocalDate.of(0, 2, 29), Priority.LOW),
                new Task("Far future", null, LocalDate.of(10000, 1, 1), Priority.LOW),
                new Task("Leap day", null, LocalDate.of(2000, 2, 29), Priority.LOW).withDone(true),
                new Task("No date", null, null, Priority.LOW));

        TaskService.ImportResult result = service.importTasks(fromFile);

        assertEquals(3, result.imported());
        assertEquals(2, result.skipped());
        assertEquals(List.of(2, 3),
                result.rejected().stream().map(TaskService.ImportResult.RejectedRow::row).toList());
        assertEquals(List.of("Year zero", "Far future"),
                result.rejected().stream().map(TaskService.ImportResult.RejectedRow::title).toList());
        for (TaskService.ImportResult.RejectedRow row : result.rejected()) {
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, row.reason());
        }
        // the good rows were saved with their dates (or without one) exactly as given
        List<Task> all = service.getAllTasks();
        assertEquals(List.of("Finish lab 4", "Leap day", "No date"),
                all.stream().map(Task::title).toList());
        assertEquals(LocalDate.of(1, 1, 1), all.get(0).dueDate());
        assertEquals(LocalDate.of(2000, 2, 29), all.get(1).dueDate());
        assertTrue(all.get(1).done());
        assertNull(all.get(2).dueDate());
    }

    @Test
    void testQuickAdd() {
        Task task = service.quickAdd("essay due fri !high");

        assertEquals("essay", task.title());
        assertEquals(LocalDate.of(2025, 3, 14), task.dueDate());
        assertEquals(Priority.HIGH, task.priority());
        assertEquals(1, service.getAllTasks().size());
    }

    @Test
    void testQuickAddWithNoTitleIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.quickAdd("due fri !high"));
        assertTrue(service.getAllTasks().isEmpty());
    }
}
