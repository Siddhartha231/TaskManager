---
name: verify-sync-retry
description: Verify Daymark outbound synchronization, lost acknowledgments, idempotent retries, and durable outbox acknowledgment using disposable test fixtures. Use for Phase 2 outbound push, acknowledgment, retry/backoff, terminal conflict, or account-isolation review.
---

# Verify Daymark sync retry

## Preconditions

- Read the root `AGENTS.md` and the contracts in `docs/SYNC-CONTRACT.md`, `docs/API-CONTRACT.md`, and `docs/AUTH-CONTRACT.md`.
- From the repository root, verify Java 21 (`java -version` and `mvn --version`) and record the current branch and `HEAD` commit (`git rev-parse --abbrev-ref HEAD` and `git rev-parse HEAD`).
- Locate the actual production outbound delivery implementation across `daymark-desktop` (outbox persistence store, authenticated HTTP transport, background sync worker, and repository/session wiring) and the server receipt implementation in `daymark-server`.
- Locate the automated JUnit and Failsafe integration test classes that exercise those production paths. If a required production path or test is missing, report the missing prerequisite and stop—standalone SQLite scripts or unauthenticated mocks that bypass Daymark's production classes cannot satisfy this verification.
- Confirm every test uses synthetic account, task, and operation UUIDs, `InMemoryCredentialStore`, temporary SQLite databases under JUnit `@TempDir` (or `:memory:` where reopen durability is not under test), and disposable loopback `HttpServer` stubs or Testcontainers PostgreSQL fixtures.
- Never read, modify, or touch the live user app-data SQLite database, OS credential store (`KeyringCredentialStore`), or real GitHub/Daymark credentials.

## Verification procedure

Verify that the automated test suite exercises the complete lost-acknowledgment and restart-retry drill through production code:

1. **Create and enqueue atomically:** Create a task through the production desktop repository/service (`SyncingTaskRepository` / `TaskService`) in a file-backed `@TempDir` SQLite database initialized by `SQLiteSchemaMigration`.
2. **Record identities and wire payload:** Capture the task's `sync_id` (`task_uuid`), the queued `operation_uuid`, the monotonic `sequence`, and the immutable `POST /api/v1/tasks` UTF-8 request bytes, confirming `sync_outbox_delivery.state` is `'pending'`.
3. **Deliver over the production path:** Send the queued operation through Daymark's production delivery client/worker with `Authorization: Bearer <token>` and `Idempotency-Key: <operation_uuid>` to a disposable test server.
4. **Commit server-side state:** Allow the disposable server (or real PostgreSQL Testcontainer in `daymark-server`) to commit the task, stored `operation_receipts` row, and `change_events` entry.
5. **Simulate lost acknowledgment:** Drop the HTTP connection or trigger a client timeout after the server commits so no HTTP `201` response reaches the desktop acknowledgment handler.
6. **Confirm pending state survives:** Verify the desktop keeps the original `sync_outbox` row and `'pending'` delivery state without advancing confirmed state or discarding the operation.
7. **Reopen durable storage:** Shut down the sync worker cleanly, close `DatabaseManager`, and reopen the same SQLite file without create mode (`?mode=rw`) in a fresh repository/engine instance.
8. **Retry identically:** Retry delivery from the reopened database and assert on the wire that `Idempotency-Key` (`operation_uuid`), HTTP method, request path, and request body bytes are byte-for-byte identical to attempt 1.
9. **Replay stored receipt:** Verify the server returns the stored `201` receipt bytes without re-executing the mutation.
10. **Verify single server effect:** Confirm exactly one logical task row, one `operation_receipts` row for that `operation_uuid`, and one create event exist on the server.
11. **Verify transactional acknowledgment:** Confirm `SQLiteOutboxStore.acknowledge` deletes the matching `sync_outbox` row (cascading to `sync_outbox_delivery`) and records the confirmed version and payload in `sync_confirmed_tasks` inside `DatabaseManager.write(...)`.
12. **Verify pull cursor immutability:** Confirm `sync_accounts.pull_cursor` is completely unchanged before and after POST, PUT, and DELETE acknowledgments.
13. **Verify newer local edits remain intact:** Confirm that if a newer `PUT` or `DELETE` is queued in `sync_outbox` for the same `task_uuid` while the `POST` is in flight, acknowledging the `POST` updates `sync_confirmed_tasks` and clears only the `POST`, leaving the newer outbox operation `'pending'` and preserving the newer local values in `task_rows`.

## Additional checks

Inspect and run the corresponding test cases for these required invariants:

- **FIFO create/update/delete ordering:** `POST` → `PUT` → `DELETE` (and recurring parent completion `PUT` before provisional successor `PUT`/`DELETE`) drain strictly in `sync_outbox.sequence` order, with empty body and no `Content-Type` header on `DELETE`.
- **Backoff, `Retry-After`, and `401` renewal:** Transient transport errors and `500`/`502`/`504` responses keep rows `'pending'` and schedule bounded exponential backoff; `429` and `503` honor `Retry-After` seconds (falling back to the documented default when absent or invalid); `401` triggers deduplicated `SessionCoordinator` token renewal without dropping queued work.
- **Terminal failure preservation and scoped blocking:** `400`, `403`, `404`, `409` (`task_exists`, `task_deleted`, `idempotency_key_reused`), `415`, and `422` mark the offending delivery row `'failed'` with its `error_code`, mark later pending operations for the same `task_uuid` (and any provisional recurring successor where `provisional_of = task_uuid`) `'blocked'`, preserve all rows in SQLite for inspection, and continue draining unrelated tasks.
- **Corrupt 2xx receipt protection:** Malformed JSON, oversized bodies, missing `version`, or mismatched task `id` on a `200`/`201` response are treated as transport/protocol failures (`'pending'`), never deleting the outbox row.
- **Account switching and sign-out fencing:** Signing out or switching from Account A to Account B increments `sessionVersion`, cancels or fences in-flight HTTP responses from Account A so they cannot mutate SQLite or UI state, keeps Account A's outbox intact, and never leaks Account A's requests under Account B's bearer token.
- **Acknowledgment rollback durability:** Injecting a deterministic SQLite failure inside the acknowledgment write transaction before `COMMIT` rolls back both the `sync_outbox` deletion and `sync_confirmed_tasks` upsert, leaving the operation `'pending'` and retryable after reopening the database file.

## Test execution

Run only the actual focused headless test classes discovered in the repository, substituting the real class names for the placeholders below:

1. **Desktop headless sync & persistence tests:**

   ```sh
   mvn --batch-mode --no-transfer-progress -pl daymark-desktop -am "-Dtest=<DiscoveredDesktopTestClasses>" -Dsurefire.failIfNoSpecifiedTests=false test
   ```

   Inspect the matching XML/TXT reports under `daymark-desktop/target/surefire-reports/` to verify every targeted test method ran.

2. **Server PostgreSQL receipt & replay integration tests (when Docker is available):**

   ```sh
   mvn --batch-mode --no-transfer-progress -pl daymark-server -am "-Dit.test=<DiscoveredServerITClasses>" -Dsurefire.skip=true failsafe:integration-test failsafe:verify
   ```

   Inspect `daymark-server/target/failsafe-reports/` to confirm the Testcontainers receipt-replay cases executed. If Docker is unavailable in the current environment, record server container verification as unavailable rather than faking or skipping silently.

3. **Approval gate (`AGENTS.md`):** Request explicit interactive user approval before running any TestFX UI tests (`TaskWorkflowTest`, `AccountControllerTest`) or the full reactor `mvn verify` suite.

Do not invent, extrapolate, or assume passing test results.

## Required report

Provide a concise verification report containing:

- **Repository state:** Branch name, `HEAD` commit SHA, and verified Java/Maven versions.
- **Production paths verified:** Exact desktop and server classes inspected.
- **Executed commands & totals:** Every exact Maven command run, report file inspected, and exact counts (`Tests run`, `Failures`, `Errors`, `Skipped`).
- **Drill observations:** Recorded `task_uuid` / `operation_uuid` behavior across simulated lost response, database reopen (`?mode=rw`), identical retry headers/body, `sync_outbox` / `sync_outbox_delivery` / `sync_confirmed_tasks` state transitions, `pull_cursor` preservation, and server `tasks` / `operation_receipts` / `change_events` counts.
- **Additional invariant outcomes:** Status of FIFO ordering, `Retry-After` / backoff, terminal `'failed'` + `'blocked'` preservation, account-switch fencing, and acknowledgment rollback.
- **Unavailable or deferred checks:** Any verification that could not run (such as Docker/Testcontainers unavailability or unapproved TestFX/full-suite runs).
