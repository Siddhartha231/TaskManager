package com.daymark.io;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
