package com.daymark.server;

import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.SyncLimits;
import com.daymark.domain.TaskValidation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.json.JsonMapper;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;

import static com.daymark.server.PostgresTaskRepository.Receipt;

@Service
class TaskMutationService {
    static final ZoneOffset EARLIEST_OFFSET = ZoneOffset.ofHours(-12);
    static final ZoneOffset LATEST_OFFSET = ZoneOffset.ofHours(14);

    private final PostgresTaskRepository repository;
    private final Clock clock;
    private final ObjectWriter json;

    TaskMutationService(PostgresTaskRepository repository, Clock clock, JsonMapper json) {
        this.repository = repository;
        this.clock = clock;
        this.json = json.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result execute(UUID account, UUID operation, Method method, UUID target, TaskWrite request) {
        byte[] fingerprint = fingerprint(request);
        repository.lockAccount(account);
        Receipt prior = repository.findReceipt(account, operation).orElse(null);
        if (prior != null) {
            if (!prior.method().equals(method.name()) || !prior.target().equals(target)
                    || !MessageDigest.isEqual(prior.fingerprint(), fingerprint)) {
                throw new ApiException(HttpStatus.CONFLICT, "idempotency_key_reused",
                        "This operation key was used for a different request.");
            }
            return new Result(prior.status(), prior.body());
        }
        if (request != null && request.dueDateOutOfRange()) {
            throw ApiException.validation(List.of(TaskWrite.DUE_DATE_OUT_OF_RANGE));
        }

        TaskEntry current = repository.find(account, target).orElse(null);
        if (method == Method.POST && current != null) {
            throw ApiException.taskConflict(current.deletedAt() != null);
        }
        if (method != Method.POST && current == null) {
            throw ApiException.notFound();
        }
        if (current != null && current.deletedAt() != null) {
            if (method != Method.DELETE) {
                throw ApiException.taskConflict(true);
            }
            return record(account, operation, method, target, fingerprint, 200, TombstoneView.from(current), null);
        }

        long version = repository.advanceVersion(account);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return switch (method) {
            case POST -> {
                TaskEntry created = fromWrite(account, request, request.createdAt(), now, version);
                repository.insert(created, null);
                TaskView view = TaskView.from(created);
                append(account, version, List.of(new Change("upsert", view)));
                yield record(account, operation, method, target, fingerprint, 201, view, version);
            }
            case PUT -> {
                TaskEntry edited = fromWrite(account, request, current.createdAt(), now, version);
                TaskEntry successor = successor(current, edited, now, request.completionLocalDate());
                repository.update(edited);
                TaskView view = TaskView.from(edited);
                if (successor == null) {
                    append(account, version, List.of(new Change("upsert", view)));
                } else {
                    repository.insert(successor, edited.id());
                    append(account, version, List.of(new Change("upsert", view),
                            new Change("upsert", TaskView.from(successor))));
                }
                yield record(account, operation, method, target, fingerprint, 200, view, version);
            }
            case DELETE -> {
                TaskEntry tombstone = new TaskEntry(account, target, current.title(), current.description(),
                        current.dueDate(), current.priority(), current.recurrence(), current.done(),
                        current.createdAt(), now, now, version);
                repository.markDeleted(account, target, now, version);
                TombstoneView view = TombstoneView.from(tombstone);
                append(account, version, List.of(new Change("delete", view)));
                yield record(account, operation, method, target, fingerprint, 200, view, version);
            }
        };
    }

    private TaskEntry successor(TaskEntry current, TaskEntry edited, Instant now, LocalDate completionLocalDate) {
        if (current.done() || !edited.done() || edited.recurrence() == Recurrence.NONE
                || repository.hasSuccessor(edited.accountId(), edited.id())) {
            return null;
        }
        UUID child = SuccessorIds.forParent(edited.id());
        TaskEntry occupied = repository.find(edited.accountId(), child).orElse(null);
        if (occupied != null) {
            throw ApiException.taskConflict(occupied.deletedAt() != null);
        }
        LocalDateTime local = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        LocalDate due = edited.recurrence().nextDueDate(edited.dueDate(), effectiveToday(now, completionLocalDate));
        // Thrown before any task row is written; the transaction also rolls back the advanced account version.
        if (!TaskWrite.supportedDueDate(due)) {
            throw ApiException.validation(List.of(new ApiError.FieldError("due_date", "out_of_range",
                    "Completing this task would schedule its next occurrence outside "
                            + TaskValidation.DUE_DATE_RANGE + ".")));
        }
        return new TaskEntry(edited.accountId(), child, edited.title(), edited.description(), due,
                edited.priority(), edited.recurrence(), false, local, now, null, edited.version());
    }

    /**
     * The approved local-date rule (API contract, "Approved local-date recurrence"): the client's local date at
     * completion, clamped to the dates some time zone shows at the accepted instant, or the UTC date when absent.
     */
    static LocalDate effectiveToday(Instant accepted, LocalDate completionLocalDate) {
        if (completionLocalDate == null) {
            return LocalDate.ofInstant(accepted, ZoneOffset.UTC);
        }
        LocalDate earliest = LocalDate.ofInstant(accepted, EARLIEST_OFFSET);
        LocalDate latest = LocalDate.ofInstant(accepted, LATEST_OFFSET);
        if (completionLocalDate.isBefore(earliest)) {
            return earliest;
        }
        return completionLocalDate.isAfter(latest) ? latest : completionLocalDate;
    }

    private static TaskEntry fromWrite(UUID account, TaskWrite request, LocalDateTime createdAt, Instant now,
                                       long version) {
        // execute() rejects out-of-range new writes after the receipt check; never store one through another path.
        if (request.dueDateOutOfRange()) {
            throw new IllegalStateException("An out-of-range due date reached a task write");
        }
        return new TaskEntry(account, request.id(), request.title(), request.description(), request.dueDate(),
                request.priority(), request.recurrence(), request.done(), createdAt, now, null, version);
    }

    private static byte[] fingerprint(TaskWrite request) {
        byte[] versioned = new byte[33];
        versioned[0] = 1;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var canonical = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                canonical.writeByte(versioned[0]);
                canonical.writeBoolean(request != null);
                if (request != null) {
                    writeText(canonical, request.title());
                    writeText(canonical, request.description());
                    writeText(canonical, request.dueDate() == null ? null : request.dueDate().toString());
                    writeText(canonical, request.priority().name());
                    writeText(canonical, request.recurrence().name());
                    canonical.writeBoolean(request.done());
                    writeText(canonical, request.createdAt() == null ? null
                            : DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(request.createdAt()));
                    // Appended only when present, so receipts stored before this field keep their fingerprints.
                    if (request.completionLocalDate() != null) {
                        canonical.writeBoolean(true);
                        writeText(canonical, request.completionLocalDate().toString());
                    }
                }
            }
            System.arraycopy(digest.digest(), 0, versioned, 1, 32);
            return versioned;
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new IllegalStateException("Could not encode a Daymark operation fingerprint", ex);
        }
    }

    // Length-prefixed UTF-16 code units preserve the normalized values independently of Jackson configuration.
    private static void writeText(DataOutputStream canonical, String text) throws IOException {
        canonical.writeInt(text == null ? -1 : text.length());
        if (text != null) {
            canonical.writeChars(text);
        }
    }

    private void append(UUID account, long version, List<Change> changes) {
        repository.appendEvent(account, version, json.writeValueAsString(changes));
    }

    private Result record(UUID account, UUID operation, Method method, UUID target, byte[] fingerprint, int status,
                          Object view, Long eventVersion) {
        byte[] body = json.writeValueAsBytes(view);
        // Stored receipts use ESCAPE_NON_ASCII and must remain bounded by SyncLimits.MAX_RECEIPT_BYTES.
        if (body.length > SyncLimits.MAX_RECEIPT_BYTES) {
            throw new IllegalStateException("Receipt size " + body.length
                    + " exceeds SyncLimits.MAX_RECEIPT_BYTES (" + SyncLimits.MAX_RECEIPT_BYTES + ")");
        }
        repository.storeReceipt(account, operation, new Receipt(method.name(), target, fingerprint, status, body),
                eventVersion);
        return new Result(status, body);
    }

    enum Method { POST, PUT, DELETE }

    record Change(String kind, Object task) { }

    record Result(int status, byte[] body) { }
}
