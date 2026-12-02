package com.daymark.service;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.TaskRepository;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.daymark.domain.TaskValidation.DUE_DATE_RANGE;
import static com.daymark.domain.TaskValidation.checkCreatedAt;
import static com.daymark.domain.TaskValidation.checkDueDate;
import static com.daymark.domain.TaskValidation.checkTitle;
import static com.daymark.domain.TaskValidation.cleanDescription;

/**
 * Sits between the UI and the repository. The UI should never talk to
 * the repository directly. This service applies the shared validation rules
 * and coordinates storage, recurring occurrences, and Undo.
 *
 * Due dates follow the shared range in TaskValidation (0001-01-01 through 9999-12-31,
 * or no date at all).
 */
public class TaskService {

    private final TaskRepository repository;
    private final QuickAddParser quickAddParser = new QuickAddParser();

    // "what day is it" comes from a clock so the tests can pin it to a fixed date. Its zone is the
    // device's chosen time zone, and every desktop notion of today uses it (SYNC-CONTRACT section 9).
    private Clock clock;

    // the most recently deleted task, kept around so the delete can be undone
    private Task lastDeleted;

    public boolean isProvisional(int id) {
        return repository.isProvisional(id);
    }

    public Set<Integer> provisionalTaskIds() {
        return repository.provisionalTaskIds();
    }

    public TaskService(TaskRepository repository) {
        this(repository, Clock.systemDefaultZone());
    }

    public TaskService(TaskRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /** Today's date in the chosen time zone. */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    public ZoneId zone() {
        return clock.getZone();
    }

    /** Switches the time zone that decides today. Stored due dates are calendar dates and never change. */
    public void setZone(ZoneId zone) {
        clock = clock.withZone(Objects.requireNonNull(zone, "zone"));
    }

    /**
     * True when a due date being entered is before today, which the UI confirms with the user
     * before saving. This is only a client question: the server accepts every in-range date.
     */
    public boolean isBeforeToday(LocalDate dueDate) {
        return dueDate != null && dueDate.isBefore(today());
    }

    public List<Task> getAllTasks() {
        return repository.findAll();
    }

    public Task createTask(String title, String description, LocalDate dueDate, Priority priority) {
        return createTask(title, description, dueDate, priority, Recurrence.NONE);
    }

    public Task createTask(String title, String description, LocalDate dueDate, Priority priority,
                           Recurrence recurrence) {
        String cleanTitle = checkTitle(title);
        checkDueDate(dueDate);
        if (priority == null) {
            priority = Priority.MEDIUM;
        }
        if (recurrence == null) {
            recurrence = Recurrence.NONE;
        }
        Task task = new Task(cleanTitle, cleanDescription(description), dueDate, priority)
                .withRecurrence(recurrence);
        return repository.insert(task);
    }

    // Creates a task from one line of text like "essay due fri !high".
    // See QuickAddParser for what it understands.
    public Task quickAdd(String text) {
        return createParsed(parseQuickAdd(text));
    }

    /** Parses one quick-add line without saving it, so the UI can ask about a past date first. */
    public Task parseQuickAdd(String text) {
        return quickAddParser.parse(text, today());
    }

    /** Saves a task returned by {@link #parseQuickAdd(String)}. */
    public Task createParsed(Task parsed) {
        return createTask(parsed.title(), parsed.description(), parsed.dueDate(),
                parsed.priority(), parsed.recurrence());
    }

    /**
     * What an import did: how many rows were saved, and which rows were not and why.
     * {@code row} is the row's position among the data rows of the file (the header is not
     * counted and blank lines are skipped), so the user can find it in a spreadsheet.
     */
    public record ImportResult(int imported, List<RejectedRow> rejected) {
        public record RejectedRow(int row, String title, String reason) { }

        public int skipped() {
            return rejected.size();
        }
    }

    /**
     * Saves tasks that came from a file. Each one goes through the same title and due-date
     * checks as everything else, and the ones that fail are skipped instead of stopping the
     * import. Returns how many were saved and why each skipped row was refused, so the UI can
     * report the affected rows instead of failing silently. Each insert saves one new task
     * and queues its create operation together in the account repository.
     */
    public ImportResult importTasks(List<Task> tasks) {
        List<ImportResult.RejectedRow> rejected = new ArrayList<>();
        int imported = 0;
        int row = 0;
        for (Task task : tasks) {
            row++;
            try {
                Task clean = task.asNewTask()
                        .withTitle(checkTitle(task.title()))
                        .withDescription(cleanDescription(task.description()));
                checkDueDate(clean.dueDate());
                checkCreatedAt(clean.createdAt());
                repository.insert(clean);
                imported++;
            } catch (IllegalArgumentException e) {
                // bad title, due date, or creation time: skip this row, but say which one and why
                rejected.add(new ImportResult.RejectedRow(row,
                        task.title() == null ? "" : task.title().trim(), e.getMessage()));
            } catch (IllegalStateException e) {
                rejected.add(new ImportResult.RejectedRow(row,
                        task.title() == null ? "" : task.title().trim(), e.getMessage()));
                for (int unattempted = row; unattempted < tasks.size(); unattempted++) {
                    rejected.add(new ImportResult.RejectedRow(unattempted + 1,
                            tasks.get(unattempted).title(), "Import stopped after a database error."));
                }
                break;
            }
        }
        return new ImportResult(imported, List.copyOf(rejected));
    }

    public Task updateTask(Task task) {
        Task clean = task.withTitle(checkTitle(task.title()))
                .withDescription(cleanDescription(task.description()));
        checkDueDate(clean.dueDate());
        return repository.inTransaction(transaction -> {
            Task current = transaction.findById(clean.id());
            if (current != null && !current.done() && clean.done()) {
                completeTask(transaction, clean);
            } else {
                transaction.update(clean);
            }
            return clean;
        });
    }

    public void markDone(int id) {
        repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task != null && !task.done()) {
                checkDueDate(task.dueDate());
                completeTask(transaction, task.withDone(true));
            }
            return null;
        });
    }

    private void completeTask(TaskRepository transaction, Task completed) {
        LocalDate localToday = today();
        Task next = nextOccurrence(completed, localToday);
        transaction.complete(completed, localToday);
        if (next != null) {
            transaction.insertProvisionalSuccessor(completed, next);
        }
    }

    public void markUndone(int id) {
        repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task != null && task.done()) {
                checkDueDate(task.dueDate());
                transaction.update(task.withDone(false));
            }
            return null;
        });
    }

    /** Returns false when the task was already gone, for example after a synced deletion. */
    public boolean deleteTask(int id) {
        return repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task == null) {
                return false;
            }
            transaction.delete(id);
            transaction.afterCommit(() -> lastDeleted = task);
            return true;
        });
    }

    public boolean canUndoDelete() {
        return lastDeleted != null;
    }

    // Puts the most recently deleted task back. Returns it, or null if there is nothing to undo.
    // Undo creates a new task identity and preserves the deleted task's fields.
    public Task undoDelete() {
        if (lastDeleted == null) {
            return null;
        }
        Task deleted = lastDeleted;
        return repository.inTransaction(transaction -> {
            Task restored = transaction.restoreDeleted(deleted);
            transaction.afterCommit(() -> lastDeleted = null);
            return restored;
        });
    }

    // A repeating task comes back as a new task with the next due date. Returns null for a
    // task that doesn't repeat. Throws when the next due date would fall outside the shared
    // range, so the caller must not have written the completion yet.
    // The date comes from the user's local today, the same date the completion sends to the server;
    // the creation time stays in UTC as the sync contract requires.
    private Task nextOccurrence(Task completed, LocalDate localToday) {
        if (completed.recurrence() == Recurrence.NONE) {
            return null;
        }
        Clock utcClock = clock.withZone(ZoneOffset.UTC);
        LocalDate next = completed.recurrence().nextDueDate(completed.dueDate(), localToday);
        if (!TaskValidation.isSupportedDueDate(next)) {
            throw new IllegalArgumentException("Completing this task would schedule its next occurrence outside "
                    + DUE_DATE_RANGE + ", so it was not marked done. Change its due date or set Repeats to Never first.");
        }
        return new Task(0, completed.title(), completed.description(), next, completed.priority(),
                false, LocalDateTime.now(utcClock), completed.recurrence(),
                SuccessorIds.forParent(completed.syncId()));
    }
}
