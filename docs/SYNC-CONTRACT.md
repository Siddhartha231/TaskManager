# Daymark synchronization contract

This document records the approved behavior for future synchronization. The JavaFX desktop app and the web app will work offline and synchronize through one shared API backed by PostgreSQL. Desktop data lives in SQLite and web data lives in IndexedDB. Calendar subscribers consume feeds from the API and have no role in task writes.

Today, [`Task`](../daymark-core/src/main/java/com/daymark/domain/Task.java) holds an integer ID and a local creation time. [`TaskRepository`](../daymark-desktop/src/main/java/com/daymark/persistence/TaskRepository.java) looks up and deletes tasks by integer ID, and [`SQLiteTaskRepository`](../daymark-desktop/src/main/java/com/daymark/persistence/SQLiteTaskRepository.java) generates IDs on insert and physically deletes rows. The approved behavior below describes the future implementation.

## Approved decisions

### 1. Stable task identity

Each task has a UUID shared by every client and the server. The creating client assigns it before the first local save, including offline creation. Edits and immutable task copies preserve it. The API identifies tasks by UUID. Every synchronization operation also has its own UUID, so multiple edits to one task can be acknowledged and retried separately.

### 2. Migration of existing SQLite task IDs

Keep existing SQLite integer primary keys as local identifiers. A versioned SQLite migration assigns a unique, required `sync_id` to each existing task in a single transaction. It preserves the integer IDs, task fields, and historical creation times. Reopening or retrying after a successful migration reuses the stored UUIDs. An interrupted migration rolls back as a unit.

Require explicit account linking before uploading existing local tasks. Two independently migrated copies of the same old database can receive different UUIDs and produce duplicates if both are uploaded. There is no automatic matching by title or integer ID. Copies made after migration carry the stored UUIDs.

### 3. Server-controlled modification timestamps

The server assigns UTC `updated_at` on an accepted write and `deleted_at` on deletion. Clients keep the authoritative values they receive. Historical `createdAt` remains task history. The server change number determines which version wins even when timestamps match or clocks move backward.

### 4. Deletion markers and stale edits

A server delete leaves a tombstone with the task UUID, deletion time, and change number. Clients hide the task when applying the tombstone. If an edit commits first, the subsequent delete hides it. If the delete commits first, a later edit receives a terminal conflict and cannot resurrect the task. A create cannot reuse a tombstoned UUID. Explicit Undo creates a new task with a fresh UUID, consistent with [`TaskService.undoDelete()`](../daymark-desktop/src/main/java/com/daymark/service/TaskService.java) reinserting a copy today.

### 5. Synchronization cursor and ordering

Each account has an append-only change log and a transactionally updated counter. All writers for that account hold the same counter-row lock through commit. The task mutation, change event, and operation receipt commit together. A higher change number can become visible only after lower committed changes are visible. An event carries the resulting state or tombstone for every task affected by the operation.

A first-time client replays from zero. Each pull returns a page of changes in increasing order after the client's saved cursor. The client applies the page and saves its last processed position in one local transaction. Applying a page twice is safe because each task's version prevents older data from replacing newer state. An empty page keeps the cursor where it is. A push acknowledgment never advances the pull cursor, since it can arrive before earlier changes have been pulled. V1 retains change events, tombstones, and operation receipts.

A timestamp query with a UUID tie-breaker needs less storage, but a write with an earlier timestamp can commit after a client has already moved past it. The ordered log avoids that gap at the cost of log storage and serializing writes within one account.

### 6. Last-write-wins

For edits to a live task, the last accepted write in server commit order wins for the whole task. A delayed offline edit can overwrite a newer-looking edit on another device. Fields are not merged. Deletion keeps its separate tombstone rule. Recurring completion updates the parent and creates its successor together, with a stable successor UUID derived from the parent UUID. One occurrence gets at most one successor, including when two clients complete it or when it is marked undone and done again. The [approved UTC and UUIDv5 rules](API-CONTRACT.md#approved-lesson-10-recurrence-interoperability) define which successor every implementation derives.

### 7. Retry and idempotency

Create, update, and delete are explicit operations. A create for an existing task UUID cannot overwrite it, and an update cannot insert a missing task. The server derives account ownership from authentication and checks receipts by account and operation UUID. The same operation UUID and payload return the stored result without another mutation or change event. Reusing the operation UUID with a different payload fails. Clients retry a transient failure with the original operation UUID and payload. Terminal conflicts are surfaced and stop automatic retry of the rejected operation.

### 8. Offline behavior

The UI reads and writes local storage. Each local mutation and its queued operation commit together before the UI reports that the edit was saved locally. The outbox survives application restarts, and related operations such as a create followed by an edit keep their order when sent. Pending edits remain separate from the last confirmed server state, so pulls do not erase pending work. Acknowledgments clear the matching pending operation. Applying a remote change never creates an outbox entry. Tasks, pending operations, and cursors are scoped to the account on both clients.

### 9. Due-date write range and legacy rows

Both clients accept a `due_date` only from `0001-01-01` through `9999-12-31`, inclusive; no date (`null`) stays allowed. The range is defined once, in [`TaskValidation`](../daymark-core/src/main/java/com/daymark/domain/TaskValidation.java) in `daymark-core`, and the desktop (`TaskService`, `QuickAddParser`, the `TaskEditor` dialog, CSV import) and the server ([`TaskWrite`](../daymark-server/src/main/java/com/daymark/server/TaskWrite.java)) apply that one definition, so a date the desktop stores can always be uploaded. The server contract does not change: a new operation outside the range gets `422 validation_failed` with field `due_date` and code `out_of_range`, an identical retry of an operation committed before the rule replays its stored response, and a completion whose successor would fall outside the range rolls back as a whole.

Desktop rules that follow from it:

- **New writes.** Creating, editing, quick add and CSV import refuse an out-of-range date with the shared message, the way they refuse a blank title. CSV import keeps its policy of skipping invalid rows and importing the rest; the status line names every skipped row and the reason instead of failing silently.
- **Recurring completion.** The service computes the successor before writing the completion. When the next occurrence would fall after `9999-12-31`, the completion is refused with a message and the task stays undone, matching the server, which rejects the whole completion. A parent is never left completed without its required successor.
- **Legacy rows.** A desktop database can already hold out-of-range dates from earlier versions. They are read, listed and exported exactly as stored; startup is never blocked and nothing is rewritten or deleted. The task list marks them with ⚠ and a tooltip. No new write may carry such a date: editing, marking done or undone, or re-importing a legacy row is refused until the user changes or clears its date in the editor, which is the explicit correction step. Undoing a delete re-creates the row exactly as it was stored, so it stays a legacy row.
- **Linking and first upload.** After explicit account linking, legacy rows with an out-of-range date are excluded from the first upload and never enter the outbox, so no queued operation can be one the server permanently rejects with 422. They are flagged for the user and upload normally once their date is corrected or cleared. Nothing is uploaded, corrected or removed automatically.

The upload preview and the sync flag belong to the Phase 2 client work; the desktop already shows the row marker.

## Examples

The examples use `T` for one task UUID and begin with both clients at pull cursor `40`.

| Scenario | Result |
| --- | --- |
| **Create offline.** Desktop creates `T`, “Draft outline,” and queues operation `A`. It reconnects and the server commits change `41`, but the response is lost. | Desktop retries `A` and receives the original result. The server has one task and one create event. Web pulls `41` and displays the task. |
| **Edit.** Web renames `T` to “Draft chapter” and submits operation `B`. | The server commits `42` with a new `updated_at`. Desktop applies `42` to its existing copy of `T`. |
| **Concurrent edits.** Both clients edit from version `42`. Web's “Chapter 1” commits at `43`, then desktop's “Outline v2” commits at `44`. | Both clients converge on “Outline v2.” Reversing the commit order makes “Chapter 1” win. |
| **Interrupted pull.** A client at `42` downloads `43` and `44`, then closes before its local transaction commits. | On restart it still has cursor `42` and fetches both changes again. It saves `44` together with the applied page. |
| **Delete versus stale edit.** Web deletes `T` at `45`. Desktop reconnects with an offline edit based on `44`. | The server rejects the edit and desktop hides `T` after applying the tombstone. If the edit had committed first, the subsequent delete would still hide `T`. |

The [Phase 1 task API contract](API-CONTRACT.md) defines the endpoint paths, request and response shapes, error handling, page limits, and how clients use opaque cursors.

## Unresolved questions

- How should the UI show an initial upload preview, help users handle independently migrated duplicates and the legacy out-of-range rows that decision 9 keeps out of the first upload, and present terminal conflicts or blocked follow-up edits?
- When should a later release compact history, and how will clients resynchronize after an expired cursor or a server restore while preserving pending work?

## Verification for future implementation

Use temporary SQLite fixtures and real PostgreSQL integration tests to cover migration rollback and reopen, lost and concurrent retries, and two writers committing while another client pulls. Exercise both edit orders and both edit-versus-delete orders, concurrent recurring completion, restart with pending writes, pull-page replay, first-time synchronization, and account isolation. Include browser restart coverage for the IndexedDB outbox and cursor.
