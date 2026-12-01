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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AccountWorkspaceServiceTest {

    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path directory;

    @Test
    void oneTimeLinkingApprovesAllRowsInIdOrderWithOriginalCreatedAt() throws Exception {
        Path file = directory.resolve("link-all.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var unownedRepo = new SQLiteTaskRepository(db);
            LocalDateTime createdFirst = LocalDateTime.of(2022, 1, 2, 3, 4, 5);
            LocalDateTime createdSecond = LocalDateTime.of(2023, 6, 7, 8, 9, 10);
            LocalDateTime createdThird = LocalDateTime.of(2024, 11, 12, 13, 14, 15);
            Task first = unownedRepo.insert(new Task(0, "First", null, LocalDate.of(2026, 12, 1),
                    Priority.LOW, false, createdFirst, Recurrence.NONE));
            Task second = unownedRepo.insert(new Task(0, "Second", "notes", null,
                    Priority.MEDIUM, true, createdSecond, Recurrence.NONE));
            Task third = unownedRepo.insert(new Task(0, "Third", null, LocalDate.of(2026, 12, 5),
                    Priority.HIGH, false, createdThird, Recurrence.WEEKLY));

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long accountId = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            List<AccountWorkspaceService.Candidate> candidates = accounts.preview(accountId);
            assertEquals(3, candidates.size());
            assertTrue(candidates.stream().noneMatch(AccountWorkspaceService.Candidate::isBroken));

            accounts.link(accountId, candidates);

            assertTrue(unownedRepo.findAll().isEmpty());
            assertTrue(accounts.preview(accountId).isEmpty());

            var linkedRepo = new SyncingTaskRepository(db, accountId);
            assertEquals(3, linkedRepo.findAll().size());
            assertNull(linkedRepo.uploadBlockReason(first.id()));
            assertNull(linkedRepo.uploadBlockReason(second.id()));
            assertNull(linkedRepo.uploadBlockReason(third.id()));

            List<UUID> queuedTaskUuids = outboxTaskUuids(db.getConnection());
            assertEquals(List.of(first.syncId(), second.syncId(), third.syncId()), queuedTaskUuids);
            assertEquals(3, deliveryCount(db.getConnection()));

            assertTrue(outboxBody(db.getConnection(), first.syncId()).contains("\"created_at\":\"" + createdFirst + "\""));
            assertTrue(outboxBody(db.getConnection(), second.syncId()).contains("\"created_at\":\"" + createdSecond + "\""));
            assertTrue(outboxBody(db.getConnection(), third.syncId()).contains("\"created_at\":\"" + createdThird + "\""));
        }
    }

    @Test
    void cancellationLeavesRowsUnownedWithEmptyOutboxAndOffersAgainNextSignIn() throws Exception {
        Path file = directory.resolve("cancel-link.db");
        UUID accountUuid = UUID.randomUUID();
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var unownedRepo = new SQLiteTaskRepository(db);
            Task saved = unownedRepo.insert(new Task("Legacy task", null, null, Priority.MEDIUM));

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long accountId = accounts.openAccount("https://daymark.example", accountUuid, "alice");
            List<AccountWorkspaceService.Candidate> firstPreview = accounts.preview(accountId);
            assertEquals(1, firstPreview.size());

            // User clicks Cancel instead of link().
            assertEquals(List.of(saved), unownedRepo.findAll());
            assertTrue(new SyncingTaskRepository(db, accountId).findAll().isEmpty());
            assertEquals(0, outboxCount(db.getConnection()));

            // Next sign-in still offers the unowned task.
            long reopenedAccountId = accounts.openAccount("https://daymark.example", accountUuid, "alice");
            assertEquals(accountId, reopenedAccountId);
            List<AccountWorkspaceService.Candidate> nextPreview = accounts.preview(reopenedAccountId);
            assertEquals(1, nextPreview.size());
            assertEquals(saved.syncId(), nextPreview.getFirst().taskUuid());
        }
    }

    @Test
    void repeatedLinkingIsRefusedAndNeverProducesDuplicatePosts() throws Exception {
        Path file = directory.resolve("repeat-link.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var unownedRepo = new SQLiteTaskRepository(db);
            unownedRepo.insert(new Task("Single task", null, null, Priority.MEDIUM));

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long accountId = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            List<AccountWorkspaceService.Candidate> snapshot = accounts.preview(accountId);
            accounts.link(accountId, snapshot);
            assertEquals(1, outboxCount(db.getConnection()));

            IllegalStateException repeat = assertThrows(IllegalStateException.class,
                    () -> accounts.link(accountId, snapshot));
            assertTrue(repeat.getMessage().toLowerCase().contains("refresh and try again"), repeat.getMessage());
            assertEquals(1, outboxCount(db.getConnection()));
        }
    }

    @Test
    void brokenLegacyRowsBlockLinkingUntilFixedDeletedOrCreationDateSet() throws Exception {
        Path file = directory.resolve("broken-rows.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var unownedRepo = new SQLiteTaskRepository(db);
            Task outOfRange = unownedRepo.insert(new Task("Out of range", null, LocalDate.of(0, 2, 29), Priority.LOW));
            UUID malformedDateUuid = UUID.randomUUID();
            UUID badTitleUuid = UUID.randomUUID();
            UUID nullCreatedUuid = UUID.randomUUID();
            UUID malformedCreatedUuid = UUID.randomUUID();
            try (PreparedStatement ps = db.getConnection().prepareStatement(
                    "INSERT INTO task_rows (title, due_date, priority, done, created_at, recurrence, sync_id) "
                            + "VALUES (?, ?, 'MEDIUM', 0, ?, 'NONE', ?)")) {
                ps.setString(1, "Bad due date");
                ps.setString(2, "not-a-date");
                ps.setString(3, "2024-01-01T10:00:00");
                ps.setString(4, malformedDateUuid.toString());
                ps.executeUpdate();

                ps.setString(1, "   ");
                ps.setString(2, null);
                ps.setString(3, "2024-01-01T10:00:00");
                ps.setString(4, badTitleUuid.toString());
                ps.executeUpdate();

                ps.setString(1, "Missing created");
                ps.setString(2, null);
                ps.setString(3, null);
                ps.setString(4, nullCreatedUuid.toString());
                ps.executeUpdate();

                ps.setString(1, "Malformed created");
                ps.setString(2, null);
                ps.setString(3, "yesterday");
                ps.setString(4, malformedCreatedUuid.toString());
                ps.executeUpdate();
            }

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long accountId = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            List<AccountWorkspaceService.Candidate> brokenPreview = accounts.preview(accountId);
            assertEquals(5, brokenPreview.size());
            assertTrue(brokenPreview.stream().allMatch(AccountWorkspaceService.Candidate::isBroken));
            assertFalse(brokenPreview.get(0).invalidCreatedAt());
            assertFalse(brokenPreview.get(1).invalidCreatedAt());
            assertFalse(brokenPreview.get(2).invalidCreatedAt());
            assertTrue(brokenPreview.get(3).invalidCreatedAt());
            assertTrue(brokenPreview.get(4).invalidCreatedAt());

            // Linking refuses while any broken row remains and queues nothing.
            assertThrows(IllegalStateException.class, () -> accounts.link(accountId, brokenPreview));
            assertEquals(0, outboxCount(db.getConnection()));
            assertEquals(5, unownedRepo.findAll().size());

            // Repair row 1 (out-of-range due date) and row 2 (malformed due date) via unowned repo.
            unownedRepo.update(brokenPreview.get(0).snapshot().withDueDate(LocalDate.of(2026, 12, 10)));
            unownedRepo.update(brokenPreview.get(1).snapshot().withDueDate(null));
            // Delete row 3 (blank title) and row 5 (malformed created_at) via unowned repo.
            unownedRepo.delete(brokenPreview.get(2).id());
            unownedRepo.delete(brokenPreview.get(4).id());
            // Use now as creation date on row 4 (missing created_at).
            accounts.setCreatedAtToNow(brokenPreview.get(3).id());

            // Repairs must not queue anything.
            assertEquals(0, outboxCount(db.getConnection()));

            // Using the stale preview is refused.
            IllegalStateException stale = assertThrows(IllegalStateException.class,
                    () -> accounts.link(accountId, brokenPreview));
            assertTrue(stale.getMessage().toLowerCase().contains("refresh and try again"), stale.getMessage());

            // Re-reading shows 3 healthy rows; linking succeeds and keeps upload_block_reason NULL.
            List<AccountWorkspaceService.Candidate> repaired = accounts.preview(accountId);
            assertEquals(3, repaired.size());
            assertTrue(repaired.stream().noneMatch(AccountWorkspaceService.Candidate::isBroken));

            accounts.link(accountId, repaired);

            assertTrue(unownedRepo.findAll().isEmpty());
            var linkedRepo = new SyncingTaskRepository(db, accountId);
            assertEquals(3, linkedRepo.findAll().size());
            assertNull(linkedRepo.uploadBlockReason(outOfRange.id()));
            assertEquals(3, outboxCount(db.getConnection()));
            String expectedCreatedAt = LocalDateTime.now(FIXED_CLOCK).toString();
            assertTrue(outboxBody(db.getConnection(), nullCreatedUuid)
                    .contains("\"created_at\":\"" + expectedCreatedAt + "\""));
        }
    }

    @Test
    void linkingAllLegacyRecurringPairsSetsCompletedParentRecurrenceToNone() throws Exception {
        Path file = directory.resolve("recurring-pair.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var deviceRepo = new SQLiteTaskRepository(db);
            Task parent = deviceRepo.insert(new Task(0, "Weekly review", null, LocalDate.of(2026, 11, 30),
                    Priority.HIGH, true, LocalDateTime.of(2026, 11, 23, 12, 0), Recurrence.WEEKLY));
            Task next = deviceRepo.insert(new Task(0, "Weekly review", null, LocalDate.of(2026, 12, 7),
                    Priority.HIGH, false, LocalDateTime.of(2026, 11, 30, 12, 0), Recurrence.WEEKLY));
            try (PreparedStatement ps = db.getConnection().prepareStatement(
                    "INSERT INTO sync_local_successors(parent_uuid, successor_uuid) VALUES (?, ?)")) {
                ps.setString(1, parent.syncId().toString());
                ps.setString(2, next.syncId().toString());
                ps.executeUpdate();
            }

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            List<AccountWorkspaceService.Candidate> preview = accounts.preview(account);
            assertEquals(2, preview.size());
            assertEquals(1, AccountWorkspaceService.findRecurringPairs(preview).size());

            accounts.link(account, preview);

            assertTrue(deviceRepo.findAll().isEmpty());
            var linkedRepo = new SyncingTaskRepository(db, account);
            assertEquals(Recurrence.NONE, linkedRepo.findById(parent.id()).recurrence());
            assertEquals(Recurrence.WEEKLY, linkedRepo.findById(next.id()).recurrence());
            assertNull(linkedRepo.uploadBlockReason(parent.id()));
            assertNull(linkedRepo.uploadBlockReason(next.id()));

            String parentPostBody = outboxBody(db.getConnection(), parent.syncId());
            assertTrue(parentPostBody.contains("\"recurrence\":\"NONE\""), parentPostBody);
            String nextPostBody = outboxBody(db.getConnection(), next.syncId());
            assertTrue(nextPostBody.contains("\"recurrence\":\"WEEKLY\""), nextPostBody);
        }
    }

    @Test
    void transactionRollbackMidwayThroughLinkingLeavesNoRowsLinkedAndManagerUsable() throws Exception {
        Path file = directory.resolve("rollback-link.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var unownedRepo = new SQLiteTaskRepository(db);
            unownedRepo.insert(new Task("First", null, null, Priority.LOW));
            unownedRepo.insert(new Task("Second", null, null, Priority.HIGH));

            var accounts = new AccountWorkspaceService(db, FIXED_CLOCK);
            long accountId = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            List<AccountWorkspaceService.Candidate> preview = accounts.preview(accountId);

            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("""
                        CREATE TRIGGER abort_second_outbox
                        BEFORE INSERT ON sync_outbox
                        WHEN (SELECT count(*) FROM sync_outbox) >= 1
                        BEGIN
                            SELECT RAISE(ABORT, 'simulated failure on second outbox insert');
                        END
                        """);
            }

            assertThrows(IllegalStateException.class, () -> accounts.link(accountId, preview));

            assertEquals(2, unownedRepo.findAll().size());
            assertTrue(new SyncingTaskRepository(db, accountId).findAll().isEmpty());
            assertEquals(0, outboxCount(db.getConnection()));
            assertEquals(0, deliveryCount(db.getConnection()));
            assertFalse(db.inWriteTransaction());

            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("DROP TRIGGER abort_second_outbox");
            }

            // DatabaseManager stays usable and retry succeeds cleanly.
            accounts.link(accountId, accounts.preview(accountId));
            assertTrue(unownedRepo.findAll().isEmpty());
            assertEquals(2, new SyncingTaskRepository(db, accountId).findAll().size());
            assertEquals(2, outboxCount(db.getConnection()));
            assertEquals(2, deliveryCount(db.getConnection()));
        }
    }

    private static int outboxCount(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM sync_outbox")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static int deliveryCount(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM sync_outbox_delivery")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static List<UUID> outboxTaskUuids(Connection connection) throws Exception {
        List<UUID> uuids = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT task_uuid FROM sync_outbox ORDER BY sequence")) {
            while (rs.next()) {
                uuids.add(UUID.fromString(rs.getString(1)));
            }
        }
        return uuids;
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
}
