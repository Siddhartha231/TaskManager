# Daymark synchronization contract

This document records the approved synchronization behavior. The JavaFX desktop app works offline and synchronizes through a shared API backed by PostgreSQL. It stores local data in SQLite. The planned web client uses the same API and stores local data in IndexedDB. Calendar subscribers consume feeds from the API.

The desktop keeps a local integer ID for each task row and a stable UUID for synchronization. A task row always references a Daymark account.

## Approved decisions

### 1. Stable task identity

Each task has a UUID shared by every client and the server. The creating client assigns it before the first local save, including offline creation. Edits and immutable task copies preserve it. The API identifies tasks by UUID. Every synchronization operation also has its own UUID, so multiple edits to one task can be acknowledged and retried separately.

### 2. Account-only SQLite storage

Daymark opens `daymark.db` in the platform app-data directory and creates the current schema if the file is missing or empty (stamping both `PRAGMA user_version` and Daymark's `PRAGMA application_id`). Startup checks `user_version`, `application_id`, and the expected tables and columns, refusing older and unknown schemas (including foreign schemas carrying the same version number) without modifying the file. If an existing file has a hot rollback journal after an abrupt crash (`SQLITE_READONLY_ROLLBACK` on read-only inspection), startup opens it in read-write mode without creating and runs the schema check inside `BEGIN IMMEDIATE` so only SQLite's journal recovery to the last committed state runs before refusing any unsupported schema. `task_rows.sync_account_id` is required and references `sync_accounts.id`, and task UUID uniqueness (`UNIQUE(sync_account_id, sync_id)`) is scoped per account rather than database-wide so the same task UUID can exist independently in different local accounts.

### 3. Server-controlled modification timestamps

The server assigns UTC `updated_at` on an accepted write and `deleted_at` on deletion. Clients keep the authoritative values they receive. Historical `createdAt` remains task history. The server change number determines which version wins even when timestamps match or clocks move backward.

### 4. Deletion markers and stale edits

A server delete leaves a tombstone with the task UUID, deletion time, and change number. Clients hide the task when applying the tombstone. If an edit commits first, the subsequent delete hides it. If the delete commits first, a later edit receives a terminal conflict and cannot resurrect the task. A create cannot reuse a tombstoned UUID. Explicit Undo creates a new task with a fresh UUID, consistent with [`TaskService.undoDelete()`](../daymark-desktop/src/main/java/com/daymark/service/TaskService.java) reinserting a copy today.

### 5. Synchronization cursor and ordering

Each account has an append-only change log and a transactionally updated counter. All writers for that account hold the same counter-row lock through commit. The task mutation, change event, and operation receipt commit together. A higher change number can become visible only after lower committed changes are visible. An event carries the resulting state or tombstone for every task affected by the operation.

A first-time client replays from zero. Each pull returns a page of changes in increasing order after the client's saved cursor. The client applies the page and saves its last processed position in one local transaction. Applying a page twice is safe because each task's version prevents older data from replacing newer state. The first empty page supplies an account-bound zero cursor. Subsequent empty pages return the cursor they received. A push acknowledgment never advances the pull cursor, since it can arrive before earlier changes have been pulled. V1 retains change events, tombstones, and operation receipts.

A timestamp query with a UUID tie-breaker needs less storage, but a write with an earlier timestamp can commit after a client has already moved past it. The ordered log avoids that gap at the cost of log storage and serializing writes within one account.

### 6. Last-write-wins

For edits to a live task, the last accepted write in server commit order wins for the whole task. A delayed offline edit can overwrite a newer-looking edit on another device. Fields are not merged. Deletion keeps its separate tombstone rule. Recurring completion updates the parent and creates its successor together, with a stable successor UUID derived from the parent UUID. One occurrence gets at most one successor, including when two clients complete it or when it is marked undone and done again. The [approved local-date and UUIDv5 rules](API-CONTRACT.md#approved-local-date-recurrence) define which successor every implementation derives.

### 7. Retry and idempotency

Create, update, and delete are explicit operations. A create for an existing task UUID cannot overwrite it, and an update cannot insert a missing task. The server derives account ownership from authentication and checks receipts by account and operation UUID. The same operation UUID and payload return the stored result without another mutation or change event. Reusing the operation UUID with a different payload fails. Clients retry a transient failure with the original operation UUID and payload. Terminal conflicts are surfaced and stop automatic retry of the rejected operation.

### 8. Offline behavior

The UI reads and writes local storage. Each local mutation and its queued operation commit together before the UI reports that the edit was saved locally. The outbox survives application restarts, and related operations such as a create followed by an edit keep their order when sent. Pending edits remain separate from the last confirmed server state, so pulls do not erase pending work. Acknowledgments clear the matching pending operation. Applying a remote change never creates an outbox entry. Tasks, pending operations, and cursors are scoped to the account on both clients.

### 9. Today, time zones and past due dates

Approved by the project owner on 2026-12-02 (closure audit decisions D2 and D3, issue #29).

- **Time zone per device.** Each desktop keeps its own time-zone preference in local settings, defaulting to the operating system's zone. It is not synced and needs no API change. The active zone is shown in the UI.
- **One meaning of today.** Quick add, the Today view, overdue highlighting, the past-date question and recurring completion all take today from the injected `Clock` in the chosen zone. Nothing on the desktop uses the JVM default zone or UTC for a calendar date.
- **Due dates stay calendar dates.** A `due_date` is a `LocalDate` with no time or zone, so it shows the same date after a zone change and on devices in other zones. Time of day is a separate change (issue #41).
- **Past dates are a client question.** When a new or changed due date is before today, the desktop asks whether it is a past task the user forgot to add, and saves it only if they confirm. Viewing, completing or editing another field of an overdue task never asks. CSV import never asks. The server keeps accepting every date in the write range, so offline edits, clock skew and other zones are never rejected at sync time.
- **Recurring completion.** The desktop sends its local date as `completion_local_date`. The server bounds it as described in the [API contract](API-CONTRACT.md#approved-local-date-recurrence).

### 10. Due-date write range

Both clients accept a `due_date` from `0001-01-01` through `9999-12-31`, inclusive, or `null`. The desktop and server share the range defined in [`TaskValidation`](../daymark-core/src/main/java/com/daymark/domain/TaskValidation.java). For new operations, the API returns `422 validation_failed` on `due_date` with the code `invalid_date` for malformed dates, including `10000-01-01` and `+10000-01-01` because the wire format requires exactly four year digits. A valid calendar date that passes wire syntax but falls outside the range, such as `0000-12-31`, gets `out_of_range`. An identical retry of an operation committed before the rule replays its stored response. A server completion whose successor would fall outside the range rolls back as a whole.

Desktop rules that follow from it:

- **New writes.** Creating, editing, quick add and CSV import refuse out-of-range dates with the shared message. CSV import skips invalid rows and continues. The status line shows the count, and **Import Details** lists each skipped data row with its reason.
- **Recurring completion.** The desktop service checks the successor date before writing anything. If the next occurrence would fall after `9999-12-31`, the service refuses the completion and the task stays undone. On successful validation in an account workspace, the desktop queues the parent update and inserts at most one local next occurrence in the same transaction with the deterministic UUIDv5 ID (`SuccessorIds.forParent(parent.syncId())`), a due date computed from the local date in the device's time zone, and a UTC creation time, without queuing a `POST`.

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

- When should a later release compact history, and how will clients resynchronize after an expired cursor or a server restore while preserving pending work?

## Verification for future implementation

Use temporary SQLite fixtures and real PostgreSQL integration tests to cover local transaction rollback and reopen, lost and concurrent retries, and two writers committing while another client pulls. Exercise both edit orders and both edit-versus-delete orders, concurrent recurring completion, restart with pending writes, pull-page replay, first-time synchronization, and account isolation. Include browser restart coverage for the IndexedDB outbox and cursor.

`DesktopLostReceiptRestartIT` drives the desktop sync engine against the Spring
Boot API and Testcontainers PostgreSQL. A loopback proxy discards the first
committed create response and simulates a temporary feed outage. After reopening
the temporary SQLite file, the test checks the identical request and receipt,
one server-side create, and the original cursor on the first pull after
acknowledgment. Applying that page advances the cursor to the create event.

`DesktopSyncConvergenceIT` uses separate temporary SQLite files and one signed-in
account to exercise offline creation, whole-task edits in both commit orders,
edit versus delete, recurring completion at a one-event page limit, and a
replayed acknowledgment after a newer edit has been pulled. It checks the
visible task rows, confirmed versions, cursors, and committed event and receipt
counts across both replicas. The edit-versus-delete tests also check that
an edit committed before the delete is acknowledged normally while the later
tombstone hides the task, and that an edit arriving after the delete fails with
`task_deleted` and stays available for inspection.

Run the PostgreSQL integration tests from the repository root with Java 21 and
Docker running.

```sh
mvn -pl daymark-server -am "-Dit.test=PostgresContractIT,OutboundPushReceiptIT,DesktopLostReceiptRestartIT,DesktopSyncConvergenceIT,DesktopAccountIsolationIT" verify
```

The reactor command also runs unit tests, including desktop TestFX. To run only
the integration tests without a display, exclude the Surefire tests.

```sh
mvn -pl daymark-server -am "-Dit.test=PostgresContractIT,OutboundPushReceiptIT,DesktopLostReceiptRestartIT,DesktopSyncConvergenceIT,DesktopAccountIsolationIT" '-Dtest=!*' -Dsurefire.failIfNoSpecifiedTests=false verify
```

In PowerShell, quote every `-D` argument. PowerShell otherwise splits an unquoted
argument such as `-Dsurefire.failIfNoSpecifiedTests=false` at the first dot.

```powershell
mvn -pl daymark-server -am '-Dit.test=PostgresContractIT,OutboundPushReceiptIT,DesktopLostReceiptRestartIT,DesktopSyncConvergenceIT,DesktopAccountIsolationIT' '-Dtest=!*' '-Dsurefire.failIfNoSpecifiedTests=false' verify
```

`DesktopSyncConvergenceIT` also covers both desktops completing the same
repeating occurrence offline, a pending edit or delete whose receipt is lost and
replayed after the desktop reopens its SQLite file, and a provisional successor
edited before the server confirms or declines it. `DesktopAccountIsolationIT`
switches one desktop file between two accounts while a second desktop stays
signed in to one of them. The desktop TestFX test `StaleSyncRefreshTest` checks
that sync callbacks from a previous session never update a newly signed-in
workspace.

## Desktop durable queue

Every task belongs to a signed-in Daymark account. When signed out, the window
shows a home page with the app name, a one-line description, and a "Sign in with
GitHub" button. The task list and task creation are available after sign-in. The
normalized API origin and Daymark account UUID identify the workspace. Other
accounts' rows and outbox entries stay stored and hidden. Sign-in lasts until explicit Sign
out, server revocation, or reuse detection. Access tokens renew in the
background, and an expired or unrenewable access token never hides tasks while
the sign-in grant is valid. Restarting the desktop app reopens the last signed-in
account workspace, including offline. Only a rejected grant or Sign out returns
to the home page.
The workspace selection is not a security boundary between people who share one
operating-system account: anyone using that OS account can open Daymark and see and
edit the restored workspace until Sign out. Daymark does not have per-task privacy
([issue #30](https://github.com/Siddhartha231/TaskManager/issues/30)).

Desktop write transactions keep JDBC autocommit enabled and own transaction
boundaries explicitly with SQL `BEGIN IMMEDIATE`, `COMMIT`, and `ROLLBACK`. Nested
writes run inside SQLite savepoints (`SAVEPOINT`, `RELEASE SAVEPOINT`, and
`ROLLBACK TO SAVEPOINT`) so a failed inner operation rolls back cleanly without
leaking partial state into an enclosing transaction. In-memory state transitions
such as setting or clearing the Undo delete snapshot are deferred via after-commit
hooks and run only after the outermost `COMMIT` succeeds. If beginning a transaction
fails (for example, on a busy lock), nothing is left open and the database manager
stays usable for subsequent writes.

For an account workspace, each local write and its API request envelope commit
together. The outbox stores a separate operation UUID, the API method (`POST`,
`PUT`, or `DELETE`) and path, the original UTF-8 body, and the SQLite sequence
for replay in order, with an `AFTER INSERT` trigger creating the matching pending
delivery row in `sync_outbox_delivery`. Deleting a task hides it locally, and
Undo restores the hidden task's fields, including its original creation time and
due date, with a new local ID and task UUID and queues a create (`POST`).

CSV import creates tasks in the signed-in account. Each accepted row gets a
fresh task UUID and commits with one queued `POST` in its own transaction (or
savepoint when nested inside an outer write). Each row validates title, due date,
and a non-null `created_at` within `0001-01-01` through `9999-12-31`, rejecting
invalid rows per row before writing or queuing a `POST`. An imported completed
task retains its completion state and creates no next occurrence. If a database
write fails, the import stops and earlier committed rows remain saved.

Completing a repeating task in an account workspace validates that the next due
date (computed from the local date in the device's time zone) is in range, queues
the parent `PUT` with that local date as `completion_local_date`, and inserts at most
one local next occurrence in the same transaction with UUID
`SuccessorIds.forParent(parent.syncId())`, `provisional_of` set to the parent's
sync UUID, due date from `Recurrence.nextDueDate` with the same local date, UTC `created_at`, and
no queued `POST` (the server creates it in the same event as the parent `PUT`).
Inserting a provisional successor requires the parent task to exist and be marked
done in that account and the successor UUID to equal
`SuccessorIds.forParent(parent.syncId())`. While `provisional_of` is set,
`due_date` and `created_at` are local estimates made at completion. The server
clamps a stale local date (see the API contract), so after a long offline period
the confirmed due date can be later than the estimate.
Confirmation adopts the server creation time, retains any queued replacement
of the due date, and clears `provisional_of`. A row with that UUID in the account
(including a hidden row) or a confirmed tombstone for that UUID prevents another
provisional insert. Local edits and deletes before confirmation preserve
`provisional_of` and queue a `PUT` or `DELETE`. Undoing a delete creates a fresh
UUID with `provisional_of = NULL` and queues a `POST`.

### Desktop sync worker and status

One background worker serves the active account workspace. Each turn sends up to
eight pending outbox operations in SQLite sequence order, then pulls up to four
change pages. If either direction has more work, another turn follows. The
worker pulls when a workspace opens with usable access, after access renewal,
after a push acknowledgment, on **Account → Sync Now**, and every 30 seconds
after catching up while idle.

Each direction backs off independently on transport failures, with delays from
2 to 60 seconds. Both honor `Retry-After` on `429` and `503`, accepting a
nonnegative delay in seconds or an HTTP date and defaulting to 30 seconds when
the header is missing or invalid. **Sync Now** clears local backoff and honors
server retry windows. A `401` pauses both directions for the rejected access
token and requests a single session renewal. Signing out, switching accounts,
or closing Daymark cancels in-flight HTTP and scheduled work. The worker checks
the captured session before writing to SQLite, and the JavaFX callback checks
the workspace binding again before refreshing the task list.

- **Syncing** appears while requests are active or more work is ready.
- **Synced** requires usable access, a successfully applied page with
  `has_more=false`, and an empty outbox.
- **Offline** appears when access is unavailable or the worker is waiting for
  a retry with no work ready.
- **Sync issue** takes precedence when outbound operations are failed or blocked
  or the change feed has paused on a terminal response. **Sync Details** lists
  the paused feed error and the failed or blocked operations.

### Desktop outbound delivery

The worker sends the original method, path, body and operation
UUID as the idempotency key. Error responses and `DELETE` receipts are capped at
64 KiB (`SyncLimits.MIN_RECEIPT_BYTES`). Because the server can store and replay
receipts with non-ASCII and control characters escaped as 6-byte `\uXXXX`
sequences (and 12-byte surrogate pairs for 4-byte UTF-8 supplementary
characters), successful `POST` and `PUT` receipts are bounded by
`SyncLimits.maxReceiptBytes(requestBodyBytes)` in `daymark-core`: up to
`6 * requestBodyBytes` plus a 4 KiB allowance for server-added fields, floored at
64 KiB and capped at `SyncLimits.MAX_RECEIPT_BYTES` (derived from the 2 MiB
`SyncLimits.MAX_REQUEST_BYTES` ceiling). Each successful receipt removes the acknowledged
envelope and records the confirmed task or tombstone if its version is newer.
In the same transaction, the projector rebuilds the task from the newest stored
snapshot and any remaining outbound operations. Push never advances the pull
cursor.

A success response with unparseable JSON, a missing version, or a mismatched
task UUID is a transport failure. The envelope stays pending and retries with
the same idempotency key and body. The client leaves confirmed state and failure
details untouched.

Transport failures leave envelopes pending for retry. The server may already
have committed an operation when a connection closes, so the next attempt
uses the original idempotency key.

A terminal error preserves the failed envelope. Later edits to the same task or
its provisional successors stay blocked, and unrelated tasks continue.
**Sync Details** shows each failed or blocked operation's sequence, task title
and UUID when available, HTTP method, delivery state, and error code. The dialog
is read-only.

### Desktop inbound pages and task projection

The worker sends a Bearer-authenticated `GET /api/v1/changes` with an initial
page limit of 50. It omits `after` on the first pull and URL-encodes the stored
opaque cursor on later requests. Each request allows 10 seconds to connect and
20 seconds for the response. If a page exceeds the byte limit, the client
retries the same cursor at half the previous limit, down to one event. The
byte limit allows two maximum-size task snapshots and page metadata, so a
large recurring completion can fit in a one-event page.

The desktop decodes and validates the entire change page before opening a write
transaction. Events arrive in strictly increasing version order. The parent and
successor of a recurring completion travel together at the same version. Pull
and acknowledgment receipts use the same snapshot decoder, which accepts
historical server dates. The new-write date range still applies to desktop edits.

Inside one SQLite write, the desktop checks the account and session fence and
compares the stored pull cursor with the cursor sent in the request. A response
for an obsolete session or cursor is discarded. The transaction records only
newer task snapshots, rebuilds the affected rows, and saves the returned cursor.
The cursor advances even when outbound receipts already confirmed every task in
the page. A failure rolls back the whole page and leaves earlier committed pages
durable. Workspace change notifications run after commit.

A server `invalid_cursor` response pauses automatic pull for the saved cursor
while the workspace is open. The saved cursor, replica, and outbox are
preserved, and outbound delivery continues. **Sync Details** reports the
rejection. **Sync Now** can retry a terminal feed error with the same cursor.

The projector starts with the newest confirmed snapshot for each account and
task UUID. It replays retained outbox envelopes in sequence order, including
pending, failed, and blocked writes. A local-only `POST` supplies creation
history. A `PUT` replaces all six editable fields while preserving the base
creation time. A `DELETE` hides the row. Existing rows keep their integer IDs.
Confirming a provisional successor clears its provisional marker and retains
its queued edits or deletion. Projection writes directly to task storage and
creates no outbox entries.

The server creates a successor only when its stored parent changes from undone
to done, in the same change event as that parent update. If another device
already finished the occurrence, the completion is accepted without a
successor. Once the feed has delivered the parent at or after its newest
confirmed version and no change to the parent is still retained, the desktop
removes a provisional successor that has no confirmed snapshot. This check runs
when a page is applied, and when an acknowledgment arrives after the feed has
already delivered its change. A provisional successor with retained edits of
its own stays visible, and those edits remain inspectable in **Sync Details**.

A `429` or `503` response's `Retry-After` header is honored even when its body
is interrupted, stalls, or exceeds the error-body limit.

A confirmed tombstone takes precedence over every queued operation and remains
stored even when there is no local row. It hides any existing row and prevents
later upserts or local recurrence from restoring the UUID. Retained envelopes
stay in the outbox for delivery or inspection according to their delivery state.
