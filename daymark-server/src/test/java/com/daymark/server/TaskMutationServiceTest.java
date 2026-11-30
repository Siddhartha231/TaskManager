package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.daymark.server.PostgresTaskRepository.Receipt;
import static com.daymark.server.TaskMutationService.Method.DELETE;
import static com.daymark.server.TaskMutationService.Method.POST;
import static com.daymark.server.TaskMutationService.Method.PUT;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TaskMutationServiceTest {
    private static final UUID ACCOUNT = new UUID(0, 1);
    private static final UUID OPERATION = new UUID(0, 2);
    private static final UUID TASK = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
    private static final UUID SUCCESSOR = UUID.fromString("27c52644-98bc-5bcd-941c-6da63e68750a");
    private static final LocalDateTime CREATED = LocalDateTime.parse("2026-11-28T09:00:00.123456789");
    private static final Instant NOW = Instant.parse("2026-12-01T00:30:00Z");

    private final PostgresTaskRepository repository = mock(PostgresTaskRepository.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final TaskMutationService service = new TaskMutationService(repository,
            Clock.fixed(NOW, ZoneOffset.ofHours(-8)), json);

    @Test
    void createsThenReplaysNormalizedRequestUsingStoredStatusAndBytesWithoutReadingTask() {
        when(repository.advanceVersion(ACCOUNT)).thenReturn(1L);
        var created = service.execute(ACCOUNT, OPERATION, POST, TASK, create("  Outline  "));

        var receipt = ArgumentCaptor.forClass(Receipt.class);
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        order.verify(repository).find(ACCOUNT, TASK);
        order.verify(repository).advanceVersion(ACCOUNT);
        order.verify(repository).insert(new TaskEntry(ACCOUNT, TASK, "Outline", null, null, Priority.MEDIUM,
                Recurrence.NONE, false, CREATED, NOW, null, 1), null);
        order.verify(repository).appendEvent(eq(ACCOUNT), eq(1L), any(String.class));
        order.verify(repository).storeReceipt(eq(ACCOUNT), eq(OPERATION), receipt.capture(), eq(1L));
        verifyNoMoreInteractions(repository);
        assertEquals(201, created.status());
        assertEquals(201, receipt.getValue().status());
        assertArrayEquals(created.body(), receipt.getValue().body());

        // A receipt written by a previous application version can have different JSON formatting.
        byte[] original = "{ \"title\": \"Outline\" }".getBytes(StandardCharsets.UTF_8);
        when(repository.findReceipt(ACCOUNT, OPERATION)).thenReturn(Optional.of(
                new Receipt("POST", TASK, receipt.getValue().fingerprint(), 201, original)));
        clearInvocations(repository);
        TaskWrite equivalent = TaskWrite.parse(json.readTree("""
                {"done":false,"priority":null,"description":"   ","recurrence":"NONE","due_date":null,
                 "title":"Outline","id":"%s","created_at":"%s"}
                """.formatted(TASK, CREATED)), null);
        var replay = service.execute(ACCOUNT, OPERATION, POST, TASK, equivalent);

        assertEquals(201, replay.status());
        assertArrayEquals(original, replay.body());
        verifyReceiptOnly();
    }

    @Test
    void conflictingOperationReuseStopsBeforeReadingTaskState() {
        when(repository.findReceipt(ACCOUNT, OPERATION)).thenReturn(Optional.of(
                new Receipt("POST", TASK, new byte[33], 201, new byte[0])));

        var error = assertThrows(ApiException.class,
                () -> service.execute(ACCOUNT, OPERATION, POST, TASK, create("Changed")));
        assertEquals(HttpStatus.CONFLICT, error.status);
        assertEquals("idempotency_key_reused", error.error.code());
        verifyReceiptOnly();
    }

    @Test
    void freshDeleteOfTombstoneStoresReceiptWithoutAnotherVersionOrEvent() {
        Instant deleted = NOW.minusSeconds(60);
        when(repository.find(ACCOUNT, TASK)).thenReturn(Optional.of(existing(deleted)));
        var result = service.execute(ACCOUNT, OPERATION, DELETE, TASK, null);

        assertEquals(200, result.status());
        var body = json.readTree(result.body());
        assertEquals(TASK.toString(), body.get("id").stringValue());
        assertEquals("7", body.get("version").stringValue());
        assertEquals(deleted.toString(), body.get("deleted_at").stringValue());
        assertEquals(deleted.toString(), body.get("updated_at").stringValue());
        var receipt = ArgumentCaptor.forClass(Receipt.class);
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        order.verify(repository).find(ACCOUNT, TASK);
        order.verify(repository).storeReceipt(eq(ACCOUNT), eq(OPERATION), receipt.capture(), isNull());
        verifyNoMoreInteractions(repository);
        assertEquals(200, receipt.getValue().status());
        assertArrayEquals(result.body(), receipt.getValue().body());
    }

    @Test
    void updateOfTombstoneIsRejectedBeforeAnyWrite() {
        when(repository.find(ACCOUNT, TASK)).thenReturn(Optional.of(existing(NOW.minusSeconds(60))));

        var error = assertThrows(ApiException.class,
                () -> service.execute(ACCOUNT, OPERATION, PUT, TASK, completion()));
        assertEquals(HttpStatus.CONFLICT, error.status);
        assertEquals("task_deleted", error.error.code());
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        order.verify(repository).find(ACCOUNT, TASK);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void recurringCompletionWritesParentAndUuidV5SuccessorInOneEventUsingUtc() {
        when(repository.find(ACCOUNT, TASK)).thenReturn(Optional.of(existing(null)));
        when(repository.advanceVersion(ACCOUNT)).thenReturn(8L);
        var result = service.execute(ACCOUNT, OPERATION, PUT, TASK, completion());

        var parent = new TaskEntry(ACCOUNT, TASK, "Outline", "Notes", null, Priority.HIGH,
                Recurrence.DAILY, true, CREATED, NOW, null, 8);
        var successor = new TaskEntry(ACCOUNT, SUCCESSOR, "Outline", "Notes", LocalDate.parse("2026-12-02"),
                Priority.HIGH, Recurrence.DAILY, false, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), NOW, null, 8);
        var event = ArgumentCaptor.forClass(String.class);
        var receipt = ArgumentCaptor.forClass(Receipt.class);
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        order.verify(repository).find(ACCOUNT, TASK);
        order.verify(repository).advanceVersion(ACCOUNT);
        order.verify(repository).hasSuccessor(ACCOUNT, TASK);
        order.verify(repository).find(ACCOUNT, SUCCESSOR);
        order.verify(repository).update(parent);
        order.verify(repository).insert(successor, TASK);
        order.verify(repository).appendEvent(eq(ACCOUNT), eq(8L), event.capture());
        order.verify(repository).storeReceipt(eq(ACCOUNT), eq(OPERATION), receipt.capture(), eq(8L));
        verifyNoMoreInteractions(repository);

        var changes = json.readTree(event.getValue());
        assertEquals(2, changes.size());
        assertEquals("upsert", changes.get(0).get("kind").stringValue());
        assertEquals("upsert", changes.get(1).get("kind").stringValue());
        assertEquals(json.readTree(result.body()), changes.get(0).get("task"));
        assertEquals(SUCCESSOR.toString(), changes.get(1).get("task").get("id").stringValue());
        assertEquals("8", changes.get(1).get("task").get("version").stringValue());
        assertEquals(200, result.status());
        assertArrayEquals(result.body(), receipt.getValue().body());
    }

    @Test
    void rejectsNewYearZeroWriteBeforeReadingOrWritingTask() {
        TaskWrite yearZeroCreate = TaskWrite.parse(json.readTree("""
                {"id":"%s","created_at":"%s","title":"Legacy","due_date":"0000-02-29"}
                """.formatted(TASK, CREATED)), null);
        var createError = assertThrows(ApiException.class,
                () -> service.execute(ACCOUNT, OPERATION, POST, TASK, yearZeroCreate));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, createError.status);
        assertEquals(List.of(TaskWrite.DUE_DATE_OUT_OF_RANGE), createError.error.errors());
        verifyReceiptOnly();

        clearInvocations(repository);
        TaskWrite yearZeroUpdate = TaskWrite.parse(json.readTree("""
                {"title":"Legacy","description":null,"due_date":"0000-12-31","priority":"MEDIUM",
                 "recurrence":"NONE","done":false}
                """), TASK);
        var updateError = assertThrows(ApiException.class,
                () -> service.execute(ACCOUNT, OPERATION, PUT, TASK, yearZeroUpdate));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, updateError.status);
        assertEquals(List.of(TaskWrite.DUE_DATE_OUT_OF_RANGE), updateError.error.errors());
        verifyReceiptOnly();
    }

    // The successor check uses the same shared range as the desktop, so both clients refuse the
    // same completion instead of the desktop queuing one the server rejects.
    @Test
    void recurringCompletionWhoseSuccessorWouldLeaveTheRangeRollsBackBeforeAnyWrite() {
        when(repository.find(ACCOUNT, TASK)).thenReturn(Optional.of(new TaskEntry(ACCOUNT, TASK, "Last day", null,
                LocalDate.parse("9999-12-31"), Priority.HIGH, Recurrence.DAILY, false, CREATED, NOW, null, 7)));
        TaskWrite completion = TaskWrite.parse(json.readTree("""
                {"title":"Last day","description":null,"due_date":"9999-12-31","priority":"HIGH",
                 "recurrence":"DAILY","done":true}
                """), TASK);

        var error = assertThrows(ApiException.class, () -> service.execute(ACCOUNT, OPERATION, PUT, TASK, completion));

        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, error.status);
        assertEquals("validation_failed", error.error.code());
        assertEquals(List.of("due_date"), error.error.errors().stream().map(ApiError.FieldError::field).toList());
        assertEquals(List.of("out_of_range"), error.error.errors().stream().map(ApiError.FieldError::code).toList());
        assertEquals("Completing this task would schedule its next occurrence outside 0001-01-01 through 9999-12-31.",
                error.error.errors().get(0).message());
        // the parent edit, the successor, the event and the receipt are all left unwritten
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        order.verify(repository).find(ACCOUNT, TASK);
        order.verify(repository).advanceVersion(ACCOUNT);
        order.verify(repository).hasSuccessor(ACCOUNT, TASK);
        order.verify(repository).find(ACCOUNT, SUCCESSOR);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void replaysStoredReceiptForOutOfRangeWriteWithoutValidatingRange() {
        byte[] storedBody = "{\"id\":\"%s\",\"due_date\":\"0000-02-29\"}".formatted(TASK)
                .getBytes(StandardCharsets.UTF_8);
        byte[] expectedFingerprint = computeFingerprint("Outline", "0000-02-29");
        when(repository.findReceipt(ACCOUNT, OPERATION)).thenReturn(Optional.of(
                new Receipt("POST", TASK, expectedFingerprint, 201, storedBody)));

        TaskWrite replayWrite = TaskWrite.parse(json.readTree("""
                {"id":"%s","created_at":"%s","title":"  Outline  ","due_date":"0000-02-29"}
                """.formatted(TASK, CREATED)), null);
        var replay = service.execute(ACCOUNT, OPERATION, POST, TASK, replayWrite);
        assertEquals(201, replay.status());
        assertArrayEquals(storedBody, replay.body());
        verifyReceiptOnly();
    }

    private byte[] computeFingerprint(String title, String dueDate) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            var buffer = new java.io.ByteArrayOutputStream();
            var out = new java.io.DataOutputStream(buffer);
            out.writeByte(1);
            out.writeBoolean(true);
            writeText(out, title);
            writeText(out, null);
            writeText(out, dueDate);
            writeText(out, "MEDIUM");
            writeText(out, "NONE");
            out.writeBoolean(false);
            writeText(out, CREATED.toString());
            out.flush();
            byte[] versioned = new byte[33];
            versioned[0] = 1;
            System.arraycopy(digest.digest(buffer.toByteArray()), 0, versioned, 1, 32);
            return versioned;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void writeText(java.io.DataOutputStream out, String text) throws java.io.IOException {
        out.writeInt(text == null ? -1 : text.length());
        if (text != null) {
            out.writeChars(text);
        }
    }

    private void verifyReceiptOnly() {
        var order = inOrder(repository);
        order.verify(repository).lockAccount(ACCOUNT);
        order.verify(repository).findReceipt(ACCOUNT, OPERATION);
        verifyNoMoreInteractions(repository);
    }

    private TaskWrite create(String title) {
        return TaskWrite.parse(json.readTree("""
                {"id":"%s","created_at":"%s","title":"%s"}
                """.formatted(TASK, CREATED, title)), null);
    }

    private TaskWrite completion() {
        return TaskWrite.parse(json.readTree("""
                {"title":"Outline","description":"  Notes  ","due_date":null,"priority":"HIGH",
                 "recurrence":"DAILY","done":true}
                """), TASK);
    }

    private static TaskEntry existing(Instant deleted) {
        return new TaskEntry(ACCOUNT, TASK, "Old title", null, null, Priority.LOW, Recurrence.NONE,
                false, CREATED, deleted == null ? CREATED.toInstant(ZoneOffset.UTC) : deleted, deleted, 7);
    }
}
