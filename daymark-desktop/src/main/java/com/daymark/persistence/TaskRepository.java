package com.daymark.persistence;

import com.daymark.domain.Task;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * What the service layer needs from storage. TaskService only knows about this
 * interface, so the SQLite version can be swapped for something else (a different
 * database, an in-memory list for tests) without touching the service or the UI.
 */
public interface TaskRepository {

    // returns a copy of the task with its new id
    Task insert(Task task);

    default Task restoreDeleted(Task deleted) {
        return insert(deleted.asNewTask());
    }

    void update(Task task);

    // null if there is no task with that id
    Task findById(int id);

    List<Task> findAll();

    void delete(int id);

    <T> T inTransaction(Function<TaskRepository, T> action);

    default boolean isLinkedWorkspace() {
        return false;
    }

    default String uploadBlockReason(int id) {
        return null;
    }

    /**
     * Inserts a local provisional next occurrence for a completed repeating parent without
     * queuing a create operation. Returns null if a row with the successor's sync UUID
     * already exists in this workspace (including hidden rows).
     */
    Task insertProvisionalSuccessor(Task parent, Task successor);

    default boolean isProvisional(int id) {
        return false;
    }

    default Set<Integer> provisionalTaskIds() {
        return Set.of();
    }

    default boolean hasLocalSuccessor(Task parent) {
        return false;
    }

    default void insertLocalSuccessor(Task parent, Task successor) {
        insert(successor);
    }
}
