package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AccountWorkspaceServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Test
    void previewReportsParentAndLiveNextOccurrencePair() {
        Path file = directory.resolve("preview-pair.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var device = new TaskService(new SQLiteTaskRepository(db), FIXED_CLOCK);
            Task parent = device.createTask("Pay rent", null, LocalDate.of(2026, 11, 30),
                    Priority.HIGH, Recurrence.MONTHLY);
            device.markDone(parent.id());

            List<Task> all = device.getAllTasks();
            assertEquals(2, all.size());
            Task next = all.get(1);

            var accounts = new AccountWorkspaceService(db);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            List<AccountWorkspaceService.Candidate> candidates = accounts.preview(account);

            assertEquals(2, candidates.size());
            assertEquals(next.id(), candidates.get(0).nextOccurrenceId());
            assertNull(candidates.get(0).parentId());
            assertEquals(parent.id(), candidates.get(1).parentId());
            assertNull(candidates.get(1).nextOccurrenceId());

            List<AccountWorkspaceService.RecurringPair> pairs = AccountWorkspaceService.findRecurringPairs(candidates);
            assertEquals(1, pairs.size());
            assertEquals(parent.id(), pairs.getFirst().parent().id());
            assertEquals(next.id(), pairs.getFirst().nextOccurrence().id());
        }
    }

    @Test
    void reviewerScenarioLinkingOnlyParentAllowsUndoneAndDoneInLinkedWorkspace() throws Exception {
        Path file = directory.resolve("reviewer-scenario.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var deviceRepo = new SQLiteTaskRepository(db);
            var deviceService = new TaskService(deviceRepo, FIXED_CLOCK);
            Task parent = deviceService.createTask("Water plants", null, LocalDate.of(2026, 11, 30),
                    Priority.MEDIUM, Recurrence.DAILY);
            deviceService.markDone(parent.id());
            Task successor = deviceService.getAllTasks().get(1);

            var accounts = new AccountWorkspaceService(db);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            AccountWorkspaceService.Candidate parentCandidate = accounts.preview(account).stream()
                    .filter(candidate -> candidate.id() == parent.id())
                    .findFirst()
                    .orElseThrow();
            accounts.link(account, List.of(parentCandidate));

            assertEquals(List.of(successor), deviceRepo.findAll());
            assertEquals(1, outboxCount(db.getConnection()));

            var linkedService = new TaskService(new SyncingTaskRepository(db, account), FIXED_CLOCK);
            linkedService.markUndone(parent.id());
            clearOutbox(db.getConnection());

            assertDoesNotThrow(() -> linkedService.markDone(parent.id()));

            assertEquals(1, outboxCount(db.getConnection()));
            assertEquals("PUT", singleOutboxMethod(db.getConnection(), parent.syncId()));
            assertEquals(1, successorRowCount(db.getConnection(), parent.syncId()));
            assertEquals(1, linkedService.getAllTasks().size());
            assertTrue(linkedService.getAllTasks().getFirst().done());
            assertEquals(1, deviceRepo.findAll().size());
        }
    }

    @Test
    void linkingBothWithStopRepeatingClearsParentRecurrenceInRowAndOutboxPost() throws Exception {
        Path file = directory.resolve("stop-repeating.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var deviceRepo = new SQLiteTaskRepository(db);
            var deviceService = new TaskService(deviceRepo, FIXED_CLOCK);
            Task parent = deviceService.createTask("Weekly review", null, LocalDate.of(2026, 11, 30),
                    Priority.HIGH, Recurrence.WEEKLY);
            deviceService.markDone(parent.id());
            Task next = deviceService.getAllTasks().get(1);

            var accounts = new AccountWorkspaceService(db);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            List<AccountWorkspaceService.Candidate> preview = accounts.preview(account);

            assertThrows(IllegalStateException.class, () -> accounts.link(account, preview));
            assertEquals(0, outboxCount(db.getConnection()));

            accounts.link(account, preview, AccountWorkspaceService.RecurringPairChoice.STOP_REPEATING);

            assertTrue(deviceRepo.findAll().isEmpty());
            var linkedRepo = new SyncingTaskRepository(db, account);
            assertEquals(Recurrence.NONE, linkedRepo.findById(parent.id()).recurrence());
            assertEquals(Recurrence.WEEKLY, linkedRepo.findById(next.id()).recurrence());

            String parentPostBody = outboxBody(db.getConnection(), parent.syncId());
            assertTrue(parentPostBody.contains("\"recurrence\":\"NONE\""), parentPostBody);
            String nextPostBody = outboxBody(db.getConnection(), next.syncId());
            assertTrue(nextPostBody.contains("\"recurrence\":\"WEEKLY\""), nextPostBody);
        }
    }

    @Test
    void linkingWithKeepParentLocalLeavesParentOnDeviceAndLinksNextOccurrence() throws Exception {
        Path file = directory.resolve("keep-parent-local.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var deviceRepo = new SQLiteTaskRepository(db);
            var deviceService = new TaskService(deviceRepo, FIXED_CLOCK);
            Task parent = deviceService.createTask("Take vitamins", null, LocalDate.of(2026, 11, 30),
                    Priority.LOW, Recurrence.DAILY);
            deviceService.markDone(parent.id());
            Task next = deviceService.getAllTasks().get(1);

            var accounts = new AccountWorkspaceService(db);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            List<AccountWorkspaceService.Candidate> preview = accounts.preview(account);

            accounts.link(account, preview, AccountWorkspaceService.RecurringPairChoice.KEEP_PARENT_LOCAL);

            List<Task> remainingDevice = deviceRepo.findAll();
            assertEquals(1, remainingDevice.size());
            assertEquals(parent.id(), remainingDevice.getFirst().id());
            assertEquals(Recurrence.DAILY, remainingDevice.getFirst().recurrence());

            var linkedRepo = new SyncingTaskRepository(db, account);
            List<Task> linked = linkedRepo.findAll();
            assertEquals(1, linked.size());
            assertEquals(next.id(), linked.getFirst().id());
            assertEquals(1, outboxCount(db.getConnection()));
            assertEquals("POST", singleOutboxMethod(db.getConnection(), next.syncId()));

            // Subsequent preview no longer pairs the parent because its successor is already linked.
            List<AccountWorkspaceService.Candidate> afterPreview = accounts.preview(account);
            assertEquals(1, afterPreview.size());
            assertNull(afterPreview.getFirst().nextOccurrenceId());
        }
    }

    private static int outboxCount(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM sync_outbox")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static void clearOutbox(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("DELETE FROM sync_outbox");
        }
    }

    private static String singleOutboxMethod(Connection connection, UUID taskUuid) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT method FROM sync_outbox WHERE task_uuid = ?")) {
            ps.setString(1, taskUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                String method = rs.getString(1);
                assertFalse(rs.next());
                return method;
            }
        }
    }

    private static String outboxBody(Connection connection, UUID taskUuid) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT body FROM sync_outbox WHERE task_uuid = ? AND method = 'POST'")) {
            ps.setString(1, taskUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                byte[] bytes = rs.getBytes(1);
                assertFalse(rs.next());
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    private static int successorRowCount(Connection connection, UUID parentUuid) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT count(*) FROM sync_local_successors WHERE parent_uuid = ?")) {
            ps.setString(1, parentUuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getInt(1);
            }
        }
    }
}
