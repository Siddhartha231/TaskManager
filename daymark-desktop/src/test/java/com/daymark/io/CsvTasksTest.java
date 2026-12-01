package com.daymark.io;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.InMemoryTaskRepository;
import com.daymark.service.TaskService;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CsvTasksTest {

    @Test
    void exportsTaskFieldsAndEscapesSpreadsheetCells() {
        LocalDateTime created = LocalDateTime.parse("2026-03-14T09:30:00");
        Task plain = new Task(1, "Buy milk", null, null, Priority.MEDIUM, false, created, Recurrence.NONE);
        Task repeating = new Task(2, "Review, then send", "Say \"hello\"\nAdd notes",
                LocalDate.of(2026, 3, 15), Priority.HIGH, true, created, Recurrence.WEEKLY);

        assertEquals("title,description,due_date,priority,repeats,done,created_at\r\n"
                        + "Buy milk,,,MEDIUM,NONE,false,2026-03-14T09:30\r\n"
                        + "\"Review, then send\",\"Say \"\"hello\"\"\nAdd notes\",2026-03-15,HIGH,WEEKLY,true,2026-03-14T09:30\r\n",
                CsvTasks.toCsv(List.of(plain, repeating)));
    }

    @Test
    void testExportThenImportGivesTheSameTasks() {
        Task plain = new Task(1, "Finish lab 4", "due friday", LocalDate.of(2025, 3, 14), Priority.HIGH,
                false, LocalDateTime.of(2025, 3, 1, 10, 0), Recurrence.NONE);
        Task repeating = new Task(2, "Pay rent", null, LocalDate.of(2025, 4, 1), Priority.MEDIUM,
                true, LocalDateTime.of(2025, 3, 2, 9, 30), Recurrence.MONTHLY);

        List<Task> back = CsvTasks.fromCsv(CsvTasks.toCsv(List.of(plain, repeating)));

        assertEquals(2, back.size());
        // CSV imports create new task identities and preserve the exported task fields.
        Task imported = back.getFirst();
        assertNotEquals(plain.syncId(), imported.syncId());
        assertEquals(0, imported.id());
        assertEquals(plain.withId(0), new Task(imported.id(), imported.title(), imported.description(),
                imported.dueDate(), imported.priority(), imported.done(), imported.createdAt(),
                imported.recurrence(), plain.syncId()));
        assertEquals("Pay rent", back.get(1).title());
        assertEquals("", back.get(1).description());
        assertEquals(LocalDate.of(2025, 4, 1), back.get(1).dueDate());
        assertTrue(back.get(1).done());
        assertEquals(Recurrence.MONTHLY, back.get(1).recurrence());
        assertEquals(LocalDateTime.of(2025, 3, 2, 9, 30), back.get(1).createdAt());
    }

    @Test
    void testCommasQuotesAndLineBreaksSurvive() {
        Task tricky = new Task("Email Dr. Lee, re: \"late\" lab", "line one\nline two, with a comma",
                null, Priority.LOW);

        String csv = CsvTasks.toCsv(List.of(tricky));
        List<Task> back = CsvTasks.fromCsv(csv);

        assertEquals(1, back.size());
        assertEquals("Email Dr. Lee, re: \"late\" lab", back.get(0).title());
        assertEquals("line one\nline two, with a comma", back.get(0).description());
    }

    @Test
    void testImportSpreadsheetWithOnlySomeColumns() {
        String csv = "Due Date,Title\n"
                + "3/14/2025,Finish lab 4\n"
                + ",Buy groceries\n";

        List<Task> tasks = CsvTasks.fromCsv(csv);

        assertEquals(2, tasks.size());
        assertEquals("Finish lab 4", tasks.get(0).title());
        assertEquals(LocalDate.of(2025, 3, 14), tasks.get(0).dueDate());
        assertEquals(Priority.MEDIUM, tasks.get(0).priority());
        assertFalse(tasks.get(0).done());
        assertNull(tasks.get(1).dueDate());
    }

    @Test
    void testBadValuesFallBackToDefaults() {
        String csv = "title,due_date,priority,repeats,done\r\n"
                + "Study for midterm,not-a-date,URGENT,sometimes,maybe\r\n";

        Task task = CsvTasks.fromCsv(csv).get(0);

        assertEquals("Study for midterm", task.title());
        assertNull(task.dueDate());
        assertEquals(Priority.MEDIUM, task.priority());
        assertEquals(Recurrence.NONE, task.recurrence());
        assertFalse(task.done());
    }

    @Test
    void testExcelByteOrderMarkAndBlankLinesAreIgnored() {
        String csv = "﻿title,priority\n\nFinish lab 4,high\n\n";

        List<Task> tasks = CsvTasks.fromCsv(csv);

        assertEquals(1, tasks.size());
        assertEquals(Priority.HIGH, tasks.get(0).priority());
    }

    @Test
    void testMissingTitleColumnIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> CsvTasks.fromCsv("name,due\nFinish lab 4,\n"));
    }

    @Test
    void testEmptyFileGivesNoTasks() {
        assertTrue(CsvTasks.fromCsv("").isEmpty());
        assertTrue(CsvTasks.fromCsv("title,priority\n").isEmpty());
    }

    // ---- due dates: the parser reads them, the shared range is applied by TaskService ----

    @Test
    void testDueDatesAtTheRangeBoundariesAndLeapDaysAreRead() {
        String csv = "title,due_date\n"
                + "Earliest,0001-01-01\n"
                + "Latest,9999-12-31\n"
                + "Leap day,2024-02-29\n"
                + "Century leap day,2000-02-29\n"
                + "Not a leap day,2023-02-29\n";

        List<Task> tasks = CsvTasks.fromCsv(csv);

        assertEquals(LocalDate.of(1, 1, 1), tasks.get(0).dueDate());
        assertEquals(LocalDate.of(9999, 12, 31), tasks.get(1).dueDate());
        assertEquals(LocalDate.of(2024, 2, 29), tasks.get(2).dueDate());
        assertEquals(LocalDate.of(2000, 2, 29), tasks.get(3).dueDate());
        // a day that doesn't exist is not a date: it falls back to no due date, as before
        assertNull(tasks.get(4).dueDate());
    }

    @Test
    void testImportChecksSlashDatesWithoutAdjustingInvalidLeapDays() {
        String csv = "title,due_date\n"
                + "Invalid short year,2/29/25\n"
                + "Valid short year,2/29/24\n"
                + "Invalid full year,2/29/2025\n"
                + "Invalid oversized year,2/29/1000000001\n";
        TaskService service = new TaskService(new InMemoryTaskRepository());

        TaskService.ImportResult result = service.importTasks(CsvTasks.fromCsv(csv));

        assertEquals(4, result.imported());
        assertTrue(result.rejected().isEmpty());
        List<Task> saved = service.getAllTasks();
        assertNull(saved.get(0).dueDate());
        assertEquals(LocalDate.of(2024, 2, 29), saved.get(1).dueDate());
        assertNull(saved.get(2).dueDate());
        assertNull(saved.get(3).dueDate());
    }

    @Test
    void testImportNormalizesFullYearPaddingWithoutChangingTheYear() {
        String csv = "title,due_date\n"
                + "Padded high year,00000010000-01-01\n"
                + "Padded negative year,-00000000001-01-01\n"
                + "Year zero,0000-01-01\n"
                + "Padded slash year,01/01/00000010000\n"
                + "Padded negative slash year,01/01/-00000000001\n"
                + "Padded first year,1/2/+00000000001\n"
                + "Ordinary date,2026-03-14\n";
        TaskService service = new TaskService(new InMemoryTaskRepository());

        TaskService.ImportResult result = service.importTasks(CsvTasks.fromCsv(csv));

        assertEquals(2, result.imported());
        String reason = TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE;
        assertEquals(List.of(
                new TaskService.ImportResult.RejectedRow(1, "Padded high year", reason),
                new TaskService.ImportResult.RejectedRow(2, "Padded negative year", reason),
                new TaskService.ImportResult.RejectedRow(3, "Year zero", reason),
                new TaskService.ImportResult.RejectedRow(4, "Padded slash year", reason),
                new TaskService.ImportResult.RejectedRow(5, "Padded negative slash year", reason)), result.rejected());
        assertEquals(List.of(LocalDate.of(1, 1, 2), LocalDate.of(2026, 3, 14)),
                service.getAllTasks().stream().map(Task::dueDate).toList());
    }

    @Test
    void testImportRejectsRecognizableOutOfRangeDatesByRow() {
        String csv = "title,due_date\n"
                + "Year zero,0000-02-29\n"
                + "Signed beyond the range,+10000-01-01\n"
                + "Unsigned five-digit year,10000-01-01\n"
                + "Slash year zero,1/1/0000\n"
                + "Slash date beyond the range,1/1/10000\n"
                + "Oversized ISO year,1000000000-01-01\n"
                + "Oversized slash year,01/01/1000000000\n"
                + "Earliest slash year,1/1/0001\n"
                + "Two-digit zero,1/1/00\n"
                + "Two-digit year,3/14/26\n"
                + "Garbage date,not-a-date\n";

        List<Task> tasks = CsvTasks.fromCsv(csv);
        TaskService service = new TaskService(new InMemoryTaskRepository());
        TaskService.ImportResult result = service.importTasks(tasks);

        assertEquals(4, result.imported());
        String reason = TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE;
        assertEquals(List.of(
                new TaskService.ImportResult.RejectedRow(1, "Year zero", reason),
                new TaskService.ImportResult.RejectedRow(2, "Signed beyond the range", reason),
                new TaskService.ImportResult.RejectedRow(3, "Unsigned five-digit year", reason),
                new TaskService.ImportResult.RejectedRow(4, "Slash year zero", reason),
                new TaskService.ImportResult.RejectedRow(5, "Slash date beyond the range", reason),
                new TaskService.ImportResult.RejectedRow(6, "Oversized ISO year", reason),
                new TaskService.ImportResult.RejectedRow(7, "Oversized slash year", reason)),
                result.rejected());

        List<Task> saved = service.getAllTasks();
        assertEquals(List.of("Earliest slash year", "Two-digit zero", "Two-digit year", "Garbage date"),
                saved.stream().map(Task::title).toList());
        assertEquals(LocalDate.of(1, 1, 1), saved.get(0).dueDate());
        assertEquals(LocalDate.of(2000, 1, 1), saved.get(1).dueDate());
        assertEquals(LocalDate.of(2026, 3, 14), saved.get(2).dueDate());
        assertNull(saved.get(3).dueDate());

        List<Task> roundTrip = CsvTasks.fromCsv(CsvTasks.toCsv(tasks));
        assertEquals(LocalDate.of(0, 2, 29), roundTrip.get(0).dueDate());
        assertEquals(LocalDate.of(10000, 1, 1), roundTrip.get(1).dueDate());
    }

    @Test
    void testImportRejectsOutOfRangeCreatedAtByRowAndAcceptsBoundaries() {
        String csv = "title,created_at\n"
                + "Year zero,0000-01-01T10:00:00\n"
                + "Negative year,-0001-01-01T10:00:00\n"
                + "Signed five-digit year,+10000-01-01T10:00:00\n"
                + "Unsigned five-digit year,10000-01-01T10:00:00\n"
                + "Padded high year,00000010000-01-01T10:00:00\n"
                + "Earliest valid,0001-01-01T00:00:00\n"
                + "Latest valid,9999-12-31T23:59:59\n"
                + "Blank created,\n"
                + "Garbage created,not-a-timestamp\n";

        List<Task> tasks = CsvTasks.fromCsv(csv);
        TaskService service = new TaskService(new InMemoryTaskRepository());
        TaskService.ImportResult result = service.importTasks(tasks);

        assertEquals(4, result.imported());
        String reason = TaskValidation.CREATED_AT_OUT_OF_RANGE_MESSAGE;
        assertEquals(List.of(
                new TaskService.ImportResult.RejectedRow(1, "Year zero", reason),
                new TaskService.ImportResult.RejectedRow(2, "Negative year", reason),
                new TaskService.ImportResult.RejectedRow(3, "Signed five-digit year", reason),
                new TaskService.ImportResult.RejectedRow(4, "Unsigned five-digit year", reason),
                new TaskService.ImportResult.RejectedRow(5, "Padded high year", reason)),
                result.rejected());

        List<Task> saved = service.getAllTasks();
        assertEquals(List.of("Earliest valid", "Latest valid", "Blank created", "Garbage created"),
                saved.stream().map(Task::title).toList());
        assertEquals(LocalDateTime.of(1, 1, 1, 0, 0, 0), saved.get(0).createdAt());
        assertEquals(LocalDateTime.of(9999, 12, 31, 23, 59, 59), saved.get(1).createdAt());
        assertNotNull(saved.get(2).createdAt());
        assertNotNull(saved.get(3).createdAt());
    }
}
