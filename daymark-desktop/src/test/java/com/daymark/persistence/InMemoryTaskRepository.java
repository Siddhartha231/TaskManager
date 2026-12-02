package com.daymark.persistence;

import com.daymark.domain.Task;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * A TaskRepository that just keeps tasks in a map. Used by the service tests so
 * they run without a database, and it shows the service really doesn't care
 * which implementation it gets.
 */
public class InMemoryTaskRepository implements TaskRepository {

    private final Map<Integer, Task> tasks = new LinkedHashMap<>();
    private final Set<UUID> seenSyncIds = new HashSet<>();
    private final Map<Integer, UUID> provisionalOf = new HashMap<>();
    private int nextId = 1;
    private final List<java.time.LocalDate> completionLocalDates = new ArrayList<>();

    /** The local dates passed with each completion, in order, so tests can check what sync would send. */
    public List<java.time.LocalDate> completionLocalDates() {
        return List.copyOf(completionLocalDates);
    }

    @Override
    public void complete(Task completed, java.time.LocalDate completionLocalDate) {
        update(completed);
        completionLocalDates.add(completionLocalDate);
    }

    @Override
    public <T> T inTransaction(Function<TaskRepository, T> action) {
        Map<Integer, Task> snapshot = new LinkedHashMap<>(tasks);
        Set<UUID> seenSnapshot = new HashSet<>(seenSyncIds);
        Map<Integer, UUID> provisionalSnapshot = new HashMap<>(provisionalOf);
        int originalNextId = nextId;
        try {
            return action.apply(this);
        } catch (RuntimeException | Error e) {
            tasks.clear();
            tasks.putAll(snapshot);
            seenSyncIds.clear();
            seenSyncIds.addAll(seenSnapshot);
            provisionalOf.clear();
            provisionalOf.putAll(provisionalSnapshot);
            nextId = originalNextId;
            throw e;
        }
    }

    @Override
    public Task insert(Task task) {
        Task saved = task.withId(nextId++);
        tasks.put(saved.id(), saved);
        seenSyncIds.add(saved.syncId());
        return saved;
    }

    @Override
    public Task insertProvisionalSuccessor(Task parent, Task successor) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(successor, "successor");
        if (!seenSyncIds.add(successor.syncId())) {
            return null;
        }
        Task saved = successor.withId(nextId++);
        tasks.put(saved.id(), saved);
        provisionalOf.put(saved.id(), parent.syncId());
        return saved;
    }

    @Override
    public boolean isProvisional(int id) {
        return tasks.containsKey(id) && provisionalOf.containsKey(id);
    }

    @Override
    public Set<Integer> provisionalTaskIds() {
        return Set.copyOf(provisionalOf.keySet());
    }

    @Override
    public void update(Task task) {
        if (tasks.containsKey(task.id())) {
            tasks.put(task.id(), task);
        }
    }

    @Override
    public Task findById(int id) {
        return tasks.get(id);
    }

    @Override
    public List<Task> findAll() {
        return new ArrayList<>(tasks.values());
    }

    @Override
    public void delete(int id) {
        tasks.remove(id);
        provisionalOf.remove(id);
    }
}
