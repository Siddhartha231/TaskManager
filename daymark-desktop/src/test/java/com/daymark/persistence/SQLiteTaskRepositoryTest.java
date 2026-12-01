package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SQLiteTaskRepositoryTest {

    private DatabaseManager db;
    private SQLiteTaskRepository repo;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(":memory:");
        long accountId = new AccountWorkspaceService(db).openAccount(
                "https://daymark.example", new UUID(0, 1), "fixture");
        repo = new SyncingTaskRepository(db, accountId);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void testInsertAndFind() {
        Task task = repo.insert(new Task("Finish lab 4", "due friday", LocalDate.of(2025, 3, 14), Priority.HIGH));

        assertTrue(task.id() > 0);

        Task found = repo.findById(task.id());
        assertNotNull(found);
        assertEquals("Finish lab 4", found.title());
        assertEquals("due friday", found.description());
        assertEquals(LocalDate.of(2025, 3, 14), found.dueDate());
        assertEquals(Priority.HIGH, found.priority());
        assertFalse(found.done());
    }

    @Test
    void testFindByIdMissing() {
        assertNull(repo.findById(999));
    }

    @Test
    void testFindAllEmpty() {
        assertTrue(repo.findAll().isEmpty());
    }

    @Test
    void testFindAll() {
        repo.insert(new Task("Buy groceries", null, null, Priority.LOW));
        repo.insert(new Task("Study for midterm", null, null, Priority.MEDIUM));

        List<Task> all = repo.findAll();
        assertEquals(2, all.size());
        assertEquals("Buy groceries", all.get(0).title());
        assertEquals("Study for midterm", all.get(1).title());
    }

    @Test
    void testUpdate() {
        Task task = repo.insert(new Task("Buy groceries", null, null, Priority.LOW));

        repo.update(task.withTitle("Buy groceries and milk").withDone(true).withPriority(Priority.HIGH));

        Task found = repo.findById(task.id());
        assertEquals("Buy groceries and milk", found.title());
        assertTrue(found.done());
        assertEquals(Priority.HIGH, found.priority());
    }

    @Test
    void testDelete() {
        Task task = repo.insert(new Task("Study for midterm", null, null, Priority.MEDIUM));
        repo.delete(task.id());

        assertNull(repo.findById(task.id()));
        assertTrue(repo.findAll().isEmpty());
    }

    @Test
    void testRecurrenceIsSavedAndUpdated() {
        Task task = repo.insert(new Task("Pay rent", null, LocalDate.of(2025, 4, 1), Priority.HIGH)
                .withRecurrence(Recurrence.MONTHLY));
        assertEquals(Recurrence.MONTHLY, repo.findById(task.id()).recurrence());

        repo.update(task.withRecurrence(Recurrence.WEEKLY));
        assertEquals(Recurrence.WEEKLY, repo.findById(task.id()).recurrence());
    }

    @Test
    void testInsertRejectsNullAndOutOfRangeCreatedAtWithoutWriting() {
        Task nullCreated = new Task(0, "Missing createdAt", null, null, Priority.MEDIUM, false, null, Recurrence.NONE);
        assertThrows(IllegalArgumentException.class, () -> repo.insert(nullCreated));

        Task zeroYear = new Task(0, "Year zero", null, null, Priority.MEDIUM, false,
                LocalDateTime.of(0, 12, 31, 23, 59), Recurrence.NONE);
        assertThrows(IllegalArgumentException.class, () -> repo.insert(zeroYear));

        Task year10000 = new Task(0, "Year 10000", null, null, Priority.MEDIUM, false,
                LocalDateTime.of(10000, 1, 1, 0, 0), Recurrence.NONE);
        assertThrows(IllegalArgumentException.class, () -> repo.insert(year10000));

        assertTrue(repo.findAll().isEmpty());
    }
}
