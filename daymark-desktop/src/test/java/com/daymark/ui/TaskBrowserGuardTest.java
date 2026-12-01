package com.daymark.ui;

import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import com.daymark.persistence.InMemoryTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.ui.TaskBrowser.WorkspaceGuard;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskBrowserGuardTest {

    @Test
    void closingWorkspaceDuringAnOpenDialogClosesTheDialogAndBlocksWrites() {
        TaskService service = new TaskService(new InMemoryTaskRepository());
        WorkspaceGuard guard = new WorkspaceGuard();
        AtomicBoolean dialogClosed = new AtomicBoolean();
        AtomicBoolean postDialogWriteRan = new AtomicBoolean();

        Optional<Task> result = guard.runDialog(() -> {
            // Simulate sign-out or account switch while the modal dialog is waiting for user input.
            guard.close();
            return Optional.of(new Task("Should not save", null, null, Priority.MEDIUM));
        }, () -> dialogClosed.set(true));

        assertTrue(guard.isClosed());
        assertTrue(dialogClosed.get());
        assertTrue(result.isEmpty());

        if (!guard.isClosed() && result.isPresent()) {
            postDialogWriteRan.set(true);
            service.createTask(result.get().title(), null, null, Priority.MEDIUM, result.get().recurrence());
        }
        assertFalse(postDialogWriteRan.get());
        assertTrue(service.getAllTasks().isEmpty());
    }

    @Test
    void closedWorkspaceDoesNotOpenFurtherDialogsAndRunsLateCloseHooks() {
        WorkspaceGuard guard = new WorkspaceGuard();
        AtomicBoolean dialogShown = new AtomicBoolean();
        AtomicBoolean lateHookRan = new AtomicBoolean();

        guard.close();
        Optional<String> result = guard.runDialog(() -> {
            dialogShown.set(true);
            return Optional.of("ignored");
        }, () -> { });

        assertFalse(dialogShown.get());
        assertEquals(Optional.empty(), result);

        guard.registerCloseHook(() -> lateHookRan.set(true));
        assertTrue(lateHookRan.get());
    }
}
