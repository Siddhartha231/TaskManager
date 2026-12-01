---
name: verify-sqlite-outbox
description: Verify that a Daymark desktop SQLite task mutation and its pending outbox operation commit or roll back together and survive a database reopen. Use for desktop sync persistence changes and rollback or durability review.
---

# Verify the SQLite outbox

1. Read the root `AGENTS.md` and the offline behavior in `docs/SYNC-CONTRACT.md`. Locate the production desktop repository path that writes the task and queues its operation, and the JUnit test that exercises that path. If the path or test is missing, report the missing prerequisite and stop. A standalone SQLite demonstration cannot verify Daymark's transaction.
2. Confirm the test uses Daymark's production schema initialization or migration with a file-backed SQLite fixture under JUnit `@TempDir`. Use synthetic task, operation, and account UUIDs. Keep the live database and real accounts out of the test.
3. Verify that the test saves a task and its pending operation through the production repository. Then use distinct IDs for a second attempt and inject a deterministic failure after both writes execute and before commit. Assert the intended error and let the production code own the transaction. A failure before either write cannot establish rollback of both writes.
4. Verify that an independent connection sees neither row from the failed attempt and both rows from the successful attempt. Close the database and reopen the same file without create mode. Check that the committed task and outbox entry still match by account, task ID, operation ID, and payload, and that both failed rows remain absent.
5. From the repository root, check `java -version` and `mvn --version` for Java 21. Run the focused, headless JUnit test using its actual class name in place of `TestClass`:

   ```sh
   mvn --batch-mode --no-transfer-progress -pl daymark-desktop -am "-Dtest=TestClass" -Dsurefire.failIfNoSpecifiedTests=false test
   ```

   Inspect the matching report under `daymark-desktop/target/surefire-reports/` from this run. Confirm that the selected rollback and reopen cases executed. Follow the repository approval rules for any separate full-suite or UI run.
6. Report the exact command, Java version, fixture type, failure point, observed rollback and reopen results, and test totals with failures, errors, and skips. Identify any checks that were unavailable or did not run.
