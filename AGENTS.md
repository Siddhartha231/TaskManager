# Daymark contributor notes

## Build and test

- Use Codex Desktop or Codex Cloud as available. Use an appropriate Java 21 and
  TestFX environment; use native GitHub-hosted runners for cross-platform release
  packaging and smoke-test verification. Local automated verification is permitted.
- Use JDK 21 from the repository root. Check `java -version` and `mvn --version`.
  Confirm Maven reports Java 21 when multiple JDKs are installed.
- Launch the desktop app with `mvn -pl daymark-desktop -am -DskipTests install`
  followed by `mvn -f daymark-desktop/pom.xml javafx:run`. Run the full JUnit suite after
  code, test, or build changes with `mvn --batch-mode --no-transfer-progress test`.
  For a focused persistence run in PowerShell, use
  `mvn -pl daymark-desktop -am '-Dtest=DatabaseManagerTest,DatabaseStartupTest,SQLiteTaskRepositoryTest' -Dsurefire.failIfNoSpecifiedTests=false test`.
- Use `Clock.fixed` and `InMemoryTaskRepository` for service tests that depend on
  time and storage. TestFX requires a display and a window manager. CI uses Xvfb
  and Openbox on Ubuntu 24.04. On Windows, use an interactive desktop session.
  Check `<module>/target/surefire-reports/` and diagnose display or focus failures.
  Never disable tests merely to make a build pass.

The root reactor contains `daymark-core`, `daymark-desktop`, and `daymark-server`.
`mvn verify` writes each module's JaCoCo report to `target/site/jacoco/index.html`
and dependency tree to `target/dependency-tree.txt` under that module. The Spring Boot
server listens on loopback. Use authenticated test principals and synthetic fixtures
when verifying its task listing. Public authentication and persistence are future work.

## Architecture and code style

- `app` wires the layers together. `ui` handles JavaFX interactions and calls
  `TaskService`. Keep task validation and business rules in `service`, and access
  storage there through `TaskRepository`. Keep JDBC and migrations in
  `persistence`, and CSV and iCalendar conversion in `io`.
- Keep `domain` independent of JavaFX and SQLite. Update immutable `Task` records
  with their existing `with...` methods. Match the surrounding Java style with
  four-space indentation and descriptive names. Bind SQL values with
  `PreparedStatement` and close owned JDBC resources with try-with-resources.

## Database safety

- Every database-sensitive test must use synthetic SQLite fixtures in
  `:memory:` or JUnit `@TempDir`. Use an isolated child JVM with a temporary home,
  app-data directory, and working directory to test default startup. Never open
  or modify the live database in tests or smoke checks.
- Keep the platform data locations in the README, including
  `%LOCALAPPDATA%\Daymark` on Windows. An existing app-data database wins even when
  empty. Preserve the legacy source, snapshot through SQLite to include committed
  WAL data, validate before publishing, and protect any existing destination.
  Open existing and migrated files without create mode. Cover failure recovery
  and reopening from a different working directory.

## Git and CI

- Run `git status --short --branch` before editing and preserve unrelated changes.
- Use the exact branch name the user supplied or approved for the current task.
  If they have yet to approve a name, ask for the exact name and wait before
  creating or renaming a branch.
- Use a focused development branch for each feature, fix, or documentation change.
  Make small, logically grouped commits with descriptive messages. Keep unrelated
  changes in separate commits.
- Before committing, review the staged changes with `git diff --cached` and check
  them with `git diff --cached --check`.
- Before every push, run the full Maven suite on Java 21 with
  `mvn --batch-mode --no-transfer-progress test`, including TestFX. Push only after
  it passes.
- In each pull request description, summarize the changes and report the actual
  verification commands and results. Do not merge with unresolved test failures.
- When the requested changes are complete, automatically commit and push them
  to the approved development branch once verification passes and no blocking
  issues remain.
- Obtain explicit approval before merging, changing repository settings, or
  creating release tags or publishing releases.
  Never rewrite published history or overwrite published release assets without
  explicit authorization.
- Validate `.github/workflows/ci.yml` edits with `actionlint`. Keep repository
  permissions read-only and retain Surefire, dependency, and display diagnostics.
- On Windows, build the MSI with `./scripts/package-windows.ps1 -Type msi` and
  smoke-test the installed launcher with `./scripts/smoke-windows.ps1 -Launcher $launcher`.
  CI uploads the installer after the smoke check succeeds.
- After completing a task, remove its temporary local Git worktree and branch
  once you verify the worktree is clean and its commits are recoverable from
  GitHub. Keep the primary checkout and preserve unpublished work.

## Parallel agent work

- Automatically parallelize independent work when it saves time or usage. Use the
  same model for comparable work and a lower-cost model for bounded checks.
  Assign distinct files or build directories and run one TestFX suite per desktop.
- Consult a higher-capability model for a focused second opinion on data-loss risks,
  difficult design choices, or persistent failures. The primary agent integrates
  changes, reviews the diff, and verifies the combined result.
