package com.daymark.service;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.TaskRepository;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static com.daymark.domain.TaskValidation.DUE_DATE_RANGE;
import static com.daymark.domain.TaskValidation.checkDueDate;
import static com.daymark.domain.TaskValidation.checkTitle;
import static com.daymark.domain.TaskValidation.cleanDescription;
import static com.daymark.domain.TaskValidation.hasUnsupportedDueDate;

/**
 * Sits between the UI and the repository. The UI should never talk to
 * the repository directly. This service applies the shared validation rules
 * and coordinates storage, recurring occurrences, and Undo.
 *
 * Due dates follow the shared range in TaskValidation (0001-01-01 through 9999-12-31,
 * or no date at all). A row stored by an earlier version can still carry a date outside
 * it; such a row is kept as stored, but nothing new is written for it until the user
 * changes or clears the date.
 */
public class TaskService {

    private final TaskRepository repository;
    private final QuickAddParser quickAddParser = new QuickAddParser();

    // "what day is it" comes from a clock so the tests can pin it to a fixed date
    private final Clock clock;

    // the most recently deleted task, kept around so the delete can be undone
    private Task lastDeleted;

    public TaskService(TaskRepository repository) {
        this(repository, Clock.systemDefaultZone());
    }

    public TaskService(TaskRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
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
        Task parsed = quickAddParser.parse(text, LocalDate.now(clock));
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
     * report the affected rows instead of failing silently.
     */
    public ImportResult importTasks(List<Task> tasks) {
        List<ImportResult.RejectedRow> rejected = new ArrayList<>();
        int imported = 0;
        int row = 0;
        for (Task task : tasks) {
            row++;
            try {
                Task clean = task.withId(0)
                        .withTitle(checkTitle(task.title()))
                        .withDescription(cleanDescription(task.description()));
                checkDueDate(clean.dueDate());
                repository.insert(clean);
                imported++;
            } catch (IllegalArgumentException e) {
                // bad title or due date: skip this row, but say which one and why
                rejected.add(new ImportResult.RejectedRow(row,
                        task.title() == null ? "" : task.title().trim(), e.getMessage()));
            }
        }
        return new ImportResult(imported, List.copyOf(rejected));
    }

    public Task updateTask(Task task) {
        Task clean = task.withTitle(checkTitle(task.title()))
                .withDescription(cleanDescription(task.description()));
        // also covers a legacy row whose stored date is outside the range: an edit that keeps
        // that date is refused until the user changes or clears it
        checkDueDate(clean.dueDate());
        Task current = clean.done() ? repository.findById(clean.id()) : null;
        if (current != null && !current.done()) {
            completeTask(clean);
        } else {
            repository.update(clean);
        }
        return clean;
    }

    public void markDone(int id) {
        Task task = repository.findById(id);
        if (task == null || task.done()) {
            return;
        }
        requireSupportedDueDate(task);

        completeTask(task.withDone(true));
    }

    private void completeTask(Task completed) {
        // work out the next occurrence before writing anything, so a completion whose
        // successor cannot exist is refused and the task is left undone
        Task next = nextOccurrence(completed);
        repository.update(completed);
        if (next != null) {
            repository.insert(next);
        }
    }

    public void markUndone(int id) {
        Task task = repository.findById(id);
        if (task != null) {
            requireSupportedDueDate(task);
            repository.update(task.withDone(false));
        }
    }

    public void deleteTask(int id) {
        Task task = repository.findById(id);
        if (task == null) {
            return;
        }
        repository.delete(id);
        lastDeleted = task;
    }

    public boolean canUndoDelete() {
        return lastDeleted != null;
    }

    // Puts the most recently deleted task back. Returns it, or null if there is nothing to undo.
    // (It gets a new id, everything else is the same as before - including a legacy due date,
    // since this restores the row exactly as it was stored rather than writing a new one.)
    public Task undoDelete() {
        if (lastDeleted == null) {
            return null;
        }
        Task restored = repository.insert(lastDeleted);
        lastDeleted = null;
        return restored;
    }

    // A repeating task comes back as a new task with the next due date. Returns null for a
    // task that doesn't repeat. Throws when the next due date would fall outside the shared
    // range, so the caller must not have written the completion yet.
    private Task nextOccurrence(Task completed) {
        if (completed.recurrence() == Recurrence.NONE) {
            return null;
        }
        LocalDate next = completed.recurrence().nextDueDate(completed.dueDate(), LocalDate.now(clock));
        if (!TaskValidation.isSupportedDueDate(next)) {
            throw new IllegalArgumentException("Completing this task would schedule its next occurrence outside "
                    + DUE_DATE_RANGE + ", so it was not marked done. Change its due date or set Repeats to Never first.");
        }
        return new Task(0, completed.title(), completed.description(), next, completed.priority(),
                false, LocalDateTime.now(clock), completed.recurrence());
    }

    // A row stored by an earlier version can still carry a date outside the shared range. It is
    // kept as stored, but marking it done or undone would write that date again, so the user has
    // to change or clear the date first.
    private static void requireSupportedDueDate(Task task) {
        if (hasUnsupportedDueDate(task)) {
            throw new IllegalArgumentException("This task's due date (" + task.dueDate() + ") is outside "
                    + DUE_DATE_RANGE + ", so it cannot be changed yet. Edit the task and change or clear the due date first.");
        }
    }
}
