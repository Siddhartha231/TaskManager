# Daymark task API v1

The desktop and web clients use the same task API under `/api/v1`. This is the Phase 1 design for the behavior agreed in the [synchronization contract](SYNC-CONTRACT.md). Use the task list to browse the current account and the change feed to bring a local database up to date.

**Decision status.** The endpoints, schemas, ownership rules, synchronization guarantees, and module boundaries below are approved for v1. The [unresolved questions](#unresolved-questions) identify decisions still needed before the affected features ship.

## Endpoints and authentication

Every task and change endpoint requires `Authorization: Bearer <Daymark access token>` from [Daymark sign-in](AUTH-CONTRACT.md). The server derives ownership from the authenticated account and scopes every task lookup, receipt, and feed read to that account. A task UUID identifies a task within that account. Knowledge of a UUID grants no access.

| Method and path relative to `/api/v1` | Success | Behavior |
| --- | --- | --- |
| `GET /tasks?limit=50&page=…` | 200, list page | Return live tasks, including completed tasks, in ascending UUID order. Omit `page` on the first request. Resume after the last UUID on the previous page. |
| `POST /tasks` | 201, full task | Create with the client's UUID. An existing live UUID returns `409 task_exists`; a tombstoned UUID returns `409 task_deleted`. |
| `PUT /tasks/{id}` | 200, full task | Replace all six editable fields of a live task. An unknown UUID returns 404 and an owned tombstone returns `409 task_deleted`. |
| `DELETE /tasks/{id}` | 200, tombstone | Send an empty body. An unknown UUID returns 404. A fresh operation on an existing tombstone returns that tombstone without emitting another change. |
| `GET /changes?after=…&limit=50` | 200, change page | Omit `after` to replay from zero. Return committed events strictly after the supplied cursor in increasing account change order. |

Both reads accept an integer limit from 1 through 200, default 50. Pagination tokens are opaque, integrity-protected, and bound to both account and endpoint. A null `next_page` ends a browse listing. Concurrent changes can affect subsequent browse pages. A client building its first replica starts with the change feed.

## Request schemas and validation

POST and PUT accept JSON objects up to 2 MiB (`SyncLimits.MAX_REQUEST_BYTES`) with `Content-Type: application/json`. Reject unknown fields, including attempts to set ownership, version, or authoritative timestamps. The write rules below preserve the behavior of [TaskService](../daymark-desktop/src/main/java/com/daymark/service/TaskService.java) and the history in the existing [Task record](../daymark-core/src/main/java/com/daymark/domain/Task.java).

| Field | Create | Update |
| --- | --- | --- |
| `id` | Required client-generated UUID. The desktop keeps the SQLite integer ID local. | UUID in path only. |
| `created_at` | Required ISO local date-time without an offset. Preserve creation time for offline writes. | Immutable. Omit from body. |
| `title` | Required string. Apply Java `String.trim()`, then require 1–100 UTF-16 code units. | Same. |
| `description` | Optional string or null. Trim, storing null for blank or absent text. | Required key. Null clears it. |
| `due_date` | Optional real calendar date in `YYYY-MM-DD` form from `0001-01-01` through `9999-12-31` inclusive, or null. Defaults to null. A real date outside that range returns 422 with field code `out_of_range` for a new operation. | Required key. Null clears it. Same range. |
| `priority` | `LOW`, `MEDIUM`, or `HIGH`. Missing or null defaults to `MEDIUM`. | Required enum value. |
| `recurrence` | `NONE`, `DAILY`, `WEEKLY`, or `MONTHLY`. Missing or null defaults to `NONE`. | Required enum value. |
| `done` | Optional JSON boolean. Defaults to false. | Required boolean. |
| `completion_local_date` | Not accepted on create. | Optional calendar date in `YYYY-MM-DD` form, or null: the client's local date when the user marked the task done. It is used only when this update moves a live recurring task from undone to done (see [local-date recurrence](#approved-local-date-recurrence)); otherwise the server ignores it. It is never stored on the task or returned. A malformed date returns 422 with field code `invalid_date`. |

The `due_date` range applies to new mutations. Syntax, type and unknown-field errors are rejected first; the server then checks the operation's receipt, replaying an identical retry or returning `409 idempotency_key_reused` for a different request, and only then applies the range. An identical retry of an operation committed before this rule therefore still replays its stored response. The server returns dates stored before this rule as stored and never rewrites them on reads or deletes, with PostgreSQL `infinity` and `-infinity` (which the API never writes) returned as `+999999999-12-31` and `-999999999-01-01`, respectively.

The server assigns `updated_at` and, on deletion, `deleted_at` as UTC instants. The account change number supplies the task version. Version values travel as decimal strings so a browser can compare them as integers without losing precision. A client must never derive a cursor from a version or timestamp.

## Response schemas

All responses below are JSON objects. Each listed key is required unless marked optional. A nullable key stays present when its value is null.

| Representation | Fields |
| --- | --- |
| Live task | All eight task fields in the request table (every field except `completion_local_date`), with normalized values and defaults applied. Also includes `updated_at` (UTC date-time string), `deleted_at` (null), and `version` (decimal string). |
| Tombstone | `id` (UUID string), `updated_at` and `deleted_at` (UTC date-time strings), and `version` (decimal string). |
| List page | `items` (array of live tasks) and `next_page` (opaque string or null). |
| Change page | `events` (ordered array of events), `next_cursor` (opaque string), and `has_more` (boolean indicating more committed events available at read time). |
| Event | `version` (decimal string) and `changes` (nonempty array). Each change has a `kind` and a `task`. For `upsert`, the task is a full live task. For `delete`, it is a tombstone. |
| Error | `code` and `message` (strings). Field validation errors also include `errors`, an array of objects with string fields `field`, `code`, and `message`. |

## Example exchange

A desktop user creates a task offline. When it reconnects, it sends `POST /api/v1/tasks` with `Idempotency-Key: aead0f7e-b818-40ae-8ddb-6d184ed0677b`.

```json
{
  "id": "16e7a8dd-2166-4c2f-b2f4-dcb8060e6908",
  "title": "  Draft outline  ",
  "created_at": "2026-11-28T09:00:00"
}
```

The **201** response is the full stored task.

```json
{
  "id": "16e7a8dd-2166-4c2f-b2f4-dcb8060e6908",
  "title": "Draft outline",
  "description": null,
  "due_date": null,
  "priority": "MEDIUM",
  "recurrence": "NONE",
  "done": false,
  "created_at": "2026-11-28T09:00:00",
  "updated_at": "2026-11-28T14:00:05Z",
  "deleted_at": null,
  "version": "41"
}
```

The web client sends `PUT /api/v1/tasks/16e7a8dd-2166-4c2f-b2f4-dcb8060e6908` with a new operation UUID.

```json
{
  "title": "Draft chapter",
  "description": null,
  "due_date": "2026-12-01",
  "priority": "HIGH",
  "recurrence": "NONE",
  "done": false
}
```

The **200** response is the full updated task. A subsequent `GET /api/v1/tasks?limit=1` returns **200** with that same object under `items`.

```json
{
  "items": [{
    "id": "16e7a8dd-2166-4c2f-b2f4-dcb8060e6908",
    "title": "Draft chapter",
    "description": null,
    "due_date": "2026-12-01",
    "priority": "HIGH",
    "recurrence": "NONE",
    "done": false,
    "created_at": "2026-11-28T09:00:00",
    "updated_at": "2026-11-28T14:08:15Z",
    "deleted_at": null,
    "version": "42"
  }],
  "next_page": null
}
```

A `DELETE` at the same task URI with a new operation UUID returns **200** and this tombstone. The next browse listing omits the task.

```json
{
  "id": "16e7a8dd-2166-4c2f-b2f4-dcb8060e6908",
  "updated_at": "2026-11-28T14:10:00Z",
  "deleted_at": "2026-11-28T14:10:00Z",
  "version": "43"
}
```

A replica whose saved cursor covers change 42 requests `GET /api/v1/changes?after=chg_v1_e9Q4p`. The tokens in this **200** example are illustrative.

```json
{
  "events": [{
    "version": "43",
    "changes": [{
      "kind": "delete",
      "task": {
        "id": "16e7a8dd-2166-4c2f-b2f4-dcb8060e6908",
        "updated_at": "2026-11-28T14:10:00Z",
        "deleted_at": "2026-11-28T14:10:00Z",
        "version": "43"
      }
    }]
  }],
  "next_cursor": "chg_v1_7Kf2m",
  "has_more": false
}
```

Create and update events use `"kind": "upsert"` with the full live task as of that commit. Page limits count events. All tasks changed by one operation travel in one event and share its version. An empty poll returns the input cursor, or an account-bound zero cursor on a first pull.

## Commit, retry, and offline guarantees

- **Push.** Every POST, PUT, and DELETE carries a separate operation UUID in `Idempotency-Key`. The outbox keeps the original operation, target, and payload across restarts and sends dependent operations in order. A client commits each local mutation with its outbox entry in SQLite or IndexedDB.
- **Commit.** All writers for an account lock its counter row through commit. The server checks the account-scoped receipt before evaluating current task state. It commits a successful mutation, event, and receipt together. An identical retry returns the stored HTTP status and body, even after a later delete. Reusing the key with another method, target, or normalized payload returns `409 idempotency_key_reused`. Normalize JSON by field values, defaults, and the documented text rules. JSON member order and formatting have no effect.
- **Concurrent changes.** Whole-task writes to a live task follow server commit order. If the web edit commits at 42 and a delayed desktop edit commits at 43, both clients ultimately show the desktop version, including any fields the desktop overwrote. A delete hides an earlier edit and makes later edits terminal conflicts. Explicit Undo creates a fresh UUID.
- **Recurring tasks.** Completing a live recurring occurrence commits its updated state and its successor in one event. The successor UUID derives from the parent UUID. Concurrent completion and a subsequent undo/redo of completion yield at most one successor for that parent. Creating an imported task already marked done does not trigger a completion transition.
- **Pull.** Apply each page and persist its cursor together. A crash before commit leaves the old cursor available for replay. Keep pending edits separate from confirmed state, apply remote events without queuing outbound writes, and ignore older task versions. A push acknowledgment clears only its matching operation. An old receipt cannot regress confirmed state or advance the pull cursor. V1 retains events, tombstones, and receipts.

## Errors

Errors return a JSON object with a stable `code` and a human-readable `message`. Field validation errors also include an `errors` array. For example, a blank title yields **422**.

```json
{
  "code": "validation_failed",
  "message": "One or more task fields are invalid.",
  "errors": [{"field": "title", "code": "blank", "message": "Title cannot be empty."}]
}
```

| Status | Meaning and client action |
| --- | --- |
| 400 | Malformed JSON, malformed path UUID, missing or invalid operation key, invalid limit, or unusable page token or cursor. Invalid tokens include tampered, cross-account, and wrong-endpoint tokens. Preserve pending work. |
| 401 | Missing, invalid, or expired token. Include `WWW-Authenticate: Bearer`. Resume with the original pending operation after authenticating as the same account. |
| 404 | Update or delete target absent in this account. A foreign task receives the same response as an unknown task. |
| 409 | `task_exists`, `task_deleted`, or `idempotency_key_reused`. Surface the terminal conflict and stop retrying the rejected operation. |
| 413 | `payload_too_large`: request body exceeds 2 MiB (`SyncLimits.MAX_REQUEST_BYTES`). Surface the terminal error and stop retrying the rejected operation. |
| 415 / 422 | Unsupported request media type / well-formed JSON that violates the write contract. |
| 429 / 503 | Retry with backoff and the same key and payload. Honor `Retry-After` when present. Retry a lost connection after send using the same operation. |

## Approved module boundaries

| Module | Classes and responsibilities |
| --- | --- |
| `daymark-core` | `Task`, `Priority`, `Recurrence`, `QuickAddParser`, `IcsExporter`, and validation extracted from `TaskService`, including the shared `due_date` write range that `TaskWrite` reuses. Keep shared rules independent of JavaFX, Spring, HTTP, and JDBC. Map desktop integer keys locally. |
| `daymark-desktop` | `DaymarkApplication`, `DaymarkLauncher`, `TaskBrowser`, `TaskEditor`, `Theme`, `DatabaseManager`, `SQLiteTaskRepository`, and `CsvTasks`. Initially keep the existing [integer-keyed repository interface](../daymark-desktop/src/main/java/com/daymark/persistence/TaskRepository.java) and desktop service orchestration here, including session-local Undo. |
| `daymark-server` | Spring Boot 4.2.0 on Java 21. PostgreSQL stores accounts, tasks, account counters, change events, and receipts under Flyway migrations. Real PostgreSQL tests cover the five data routes with both signed Daymark tokens and injected test principals. |

The wire choices above resolve the endpoint, pagination, and error-shape questions in the synchronization contract. The durable change cursor supersedes an earlier timestamp-based pull design. A transaction stamped earlier can commit after a client has advanced past that timestamp. Holding the account counter lock through commit prevents that gap.

### Approved Lesson 9 framework amendment

The project owner approved Spring Boot 4.2.0 on Java 21 to replace the Spring Boot 3 requirement in the original Daymark Scale-Up Plan. Spring Boot 3.5.16 was the final open-source release of the 3.5 generation. Spring Boot 4.2.0 keeps Daymark on a supported open-source release and supports Java 21. This decision applies to the server module. [Spring Boot 3.5 end of OSS support](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) · [Spring Boot 4.2 system requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html)

### Approved local-date recurrence

Approved by the project owner on 2026-12-02 (closure audit decision D2, issue #29). It replaces the Lesson 10 rule that derived “today” in UTC, which could give a user east of UTC a successor that was already overdue and skip a day for a user west of UTC.

For a completion, the server computes an effective “today” from the accepted write instant `t`:

1. Let `earliest` be the calendar date of `t` at offset UTC−12:00 and `latest` its date at UTC+14:00. These are the oldest and newest dates any time zone can show at that instant.
2. If the update carries `completion_local_date`, the effective today is that date clamped to `earliest`..`latest`. A stale date from an offline completion is raised to `earliest`; a date in the future is lowered to `latest`.
3. If the update omits it or sends null, as clients written before this rule do, the effective today is the date of `t` in UTC, which was the previous rule.

The server then applies the existing [recurrence calculation](../daymark-core/src/main/java/com/daymark/domain/Recurrence.java) with the effective today. A live task moving from undone to done creates a successor when the resulting recurrence is enabled. An already-done import creates no successor. The successor inherits the resulting title, description, priority, and recurrence, starts undone, and stores the accepted UTC clock time as its local creation time.

Use [RFC 9562 UUIDv5](https://www.rfc-editor.org/rfc/rfc9562.html#section-5.5) with the fixed Daymark namespace and the lowercase, hyphenated parent UUID encoded in UTF-8. The hash input starts with the 16 namespace bytes in network order. The successor remains scoped to the same account.

| Vector | UUID |
| --- | --- |
| Namespace | 06b42873-705a-5326-9736-67e185f60337 |
| Parent | 16e7a8dd-2166-4c2f-b2f4-dcb8060e6908 |
| Successor | 27c52644-98bc-5bcd-941c-6da63e68750a |

Example: a desktop in Tokyo (UTC+09:00) completes a daily task due 2026-12-01 at 08:00 local on 2026-12-03, which is 2026-12-02T23:00Z. It sends `completion_local_date` `2026-12-03`, which lies within `2026-12-02`..`2026-12-03`, so the successor is due 2026-12-03. Under the old UTC rule it was due 2026-12-02, which was already overdue locally.

An identical retry replays the stored response, so the effective today never changes on replay. The receipt's normalized payload includes `completion_local_date`, so a retry that changes it returns `409 idempotency_key_reused`. When two clients complete the same occurrence, the first accepted completion decides the successor's date, as it already decides the successor itself.

The parent and successor share one event and version. A tombstoned successor still counts as the one successor for that parent. If an unrelated task already uses the derived UUID in this account, the completion rolls back and returns the applicable task conflict, task_exists or task_deleted. If the successor's due date would fall outside `0001-01-01` through `9999-12-31`, the whole completion rolls back, including the parent edit, event, receipt, and account version, and returns 422 `validation_failed` with a `due_date` field error coded `out_of_range`.

## Unresolved questions

1. **Restricted staging.** Deployment requires verified GitHub sign-in and the ingress and release gates in the [authentication contract](AUTH-CONTRACT.md).
2. **Recovery.** Log compaction and recovery after a server restore need separate designs. Preserve pending operations on cursor rejection.

## Acceptance tests for implementation

Use two synthetic accounts and two clients, temporary SQLite fixtures, and real PostgreSQL integration tests with Testcontainers.

| Scenario | Required observation |
| --- | --- |
| CRUD and validation | Replay the example exchange. Check normalized defaults, all six PUT fields, nullable fields, leap dates, blank titles, 100/101 UTF-16 units, invalid enum case, owner injection, and server-field rejection. The deleted task disappears from browse and remains in the feed. |
| Authorization and pagination | Missing credentials return 401. Foreign and unknown task writes yield identical 404s. Verify account isolation for reads, receipts, and cursors. Reject tokens from the other endpoint. Test default and boundary limits, last browse page, and empty change polls. |
| Lost and concurrent retries | Drop the create response after commit and issue simultaneous retries. Expect the original 201 and one create event. Replay again after deletion. Verify one tombstone, no resurrection, and 409 for a changed payload or target under the same key. |
| Conflicting writes | Force both commit orders for edits with equal timestamps. Both clients converge on the last committed live state. Exercise both edit/delete orders and repeated delete. Concurrent recurring completion produces one successor and delivers the parent and successor together even at limit one. |
| Local-date recurrence | Complete a recurring task with `completion_local_date` equal to the earliest date, the latest date, a stale date and a future date for the accepted instant, and with the field omitted. Check each successor date, including a completion just before and after midnight UTC, a DST transition, UTC−12:00 and UTC+14:00. A changed `completion_local_date` under the same key returns 409. |
| Cursor safety | Hold one writer open while another writes and a client pulls. No committed change is skipped. Kill the client while applying a page, reopen, and replay from its previous cursor. A push acknowledgment arriving ahead of the pull must leave that cursor intact. |
| Offline behavior | Preserve integer IDs, task UUIDs, and creation history on restart. Queue a create followed by an edit while offline, restart the client, and reconnect. Desktop and web converge after replay without dropping pending edits or echoing remote changes. |

## Implementation handoff

- **Implemented.** All five endpoints use account-scoped PostgreSQL persistence under Flyway migrations. The server binds to loopback. When enabled, GitHub device sign-in issues Daymark JWTs with canonical account UUID subjects. The default decoder rejects credentials. A separate signing key ring keeps browse and change cursors valid across restarts.
- **Services.** [TaskQueryService](../daymark-server/src/main/java/com/daymark/server/TaskQueryService.java) and [ChangeQueryService](../daymark-server/src/main/java/com/daymark/server/ChangeQueryService.java) validate pagination and query repositories using the account UUID resolved by the controller. [TaskMutationService](../daymark-server/src/main/java/com/daymark/server/TaskMutationService.java) coordinates writes and receipt replay. Direct service tests check pagination and repository interaction order. PostgreSQL integration tests verify transactions.
- **Next step.** Qualify restricted staging and build the client outboxes and pull processing described by the [synchronization contract](SYNC-CONTRACT.md).
- **Source boundaries.** The [Task record](../daymark-core/src/main/java/com/daymark/domain/Task.java) and the [task validation](../daymark-core/src/main/java/com/daymark/domain/TaskValidation.java) live in core; the validation holds the shared title rules and the `due_date` write range that [TaskWrite](../daymark-server/src/main/java/com/daymark/server/TaskWrite.java) reuses, so the desktop and the server cannot drift apart. [TaskService](../daymark-desktop/src/main/java/com/daymark/service/TaskService.java), desktop Undo, the integer-keyed [TaskRepository](../daymark-desktop/src/main/java/com/daymark/persistence/TaskRepository.java), and [SQLiteTaskRepository](../daymark-desktop/src/main/java/com/daymark/persistence/SQLiteTaskRepository.java) live in desktop. The [synchronization contract](SYNC-CONTRACT.md#10-due-date-write-range) records how the desktop validates due dates.
