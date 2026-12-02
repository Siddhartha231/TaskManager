# Daymark contributor notes

## Build and test

-  Use an appropriate Java 21 and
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
- Never run anything that takes over or disrupts the computer without the user's
  explicit permission. This covers TestFX and other UI tests, the full Maven
  suite, computer-use or browser automation, `javafx:run`, installer smoke tests,
  and anything else that moves the mouse, types, steals window focus, or needs the
  screen unlocked. Before each such run, ask for permission with the interactive
  question popup (in Claude Code, the AskUserQuestion tool; in other agents, their
  equivalent approval or question prompt), not with a chat message. Say what will
  run, roughly how long it will take, and that the mouse and keyboard must not be
  used meanwhile, and offer options to run now or to wait. Start only after the
  user chooses to run it, then report when it has finished. A delegated or
  background task must not start such a run itself; it hands the request back so
  the orchestrator can ask.

The root reactor contains `daymark-core`, `daymark-desktop`, and `daymark-server`.
`mvn verify` writes each module's JaCoCo report to `target/site/jacoco/index.html`
and dependency tree to `target/dependency-tree.txt` under that module. The Spring Boot
server listens on loopback by default; only the `heroku` profile binds `0.0.0.0` behind the
Heroku router (docs/HEROKU-STAGING.md). Use authenticated test principals and synthetic
fixtures when verifying its task listing. GitHub device sign-in and PostgreSQL persistence
run on the restricted Heroku staging app.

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
  `%LOCALAPPDATA%\Daymark` on Windows. The desktop stores tasks only in
  `daymark.db` there. If that file has an unknown or older schema, refuse to
  open it with a clear error; never migrate, rename, or modify it. Cover
  reopening from a different working directory.
- Every task belongs to a signed-in Daymark account (`task_rows.sync_account_id`
  is required). Never add device-only, unowned, or imported-legacy tasks, or any
  flow that links or moves existing tasks into an account. Creating tasks,
  including quick add and CSV import, always creates new tasks in the signed-in
  account.
- Save each task change and its outbox operation in one transaction. Keep sign-in
  grants in the OS credential store, never in SQLite or the outbox.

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
- Never open or update a pull request with an empty or placeholder section from
  `.github/pull_request_template.md`. Replace every HTML comment with real content:
  the reason for the change, the changes reviewers should examine, the commands
  run with their environment and test totals (failures and skips included) and
  any pending checks, the known limitations or "None", and the Daymark Scale-Up
  Plan phase and step or "Not applicable".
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

## Multi-Agent Orchestration & Model Routing

### 1. Primary Orchestrator (Current Session Model — Default: `gpt-6.1-sol`)
- Own task decomposition, cross-file context, user clarification, and final integration.
- Default to `medium` reasoning effort for planning; escalate to `high` only for ambiguous architecture or multi-service refactors.
- Never delegate vague prompts to subagents. Every subagent prompt must specify: (a) exact target files, (b) expected output/interface, and (c) verification command.

### 2. Subagent Routing Matrix
Explicitly set both `model` and `reasoning_effort` whenever spawning subagents:

- **Fast Discovery & Narrow Edits (`gpt-6-luna`)**
  - **Use when:** Read-only codebase search (`explorer`), dependency checks, docstrings, boilerplate, or single-file edits under ~80 lines with zero architectural ambiguity.
  - **Effort:** `medium`
- **Computer Use & Standard Implementation (`gpt-6.1-terra`)**
  - **Use when:** Any GUI/browser/visual verification (Computer Use), multi-file feature work (`worker`), standard bug fixes, or retrying any task where `gpt-6-luna` failed once.
  - **Effort:** `medium` by default; `high` if debugging state/UI mismatches.
- **High-Level Review & Hard Architecture (`gpt-6.2-astra`)**
  - **Use when:** Pre-PR security/correctness audits, subtle concurrency/memory bugs, or high-risk architectural sign-off. Do not use for routine code writing.
  - **Effort:** `high` (never spawn Astra at `low` effort). Set `sandbox_mode` to read-only during reviews so it outputs concrete, line-anchored critiques without mutating files.

### 3. Parallelization Guardrails
- **Parallelize freely for reads:** Spawn multiple `explorer` subagents (`gpt-6-luna`, `medium` effort) in parallel to map unfamiliar directories, trace callers, or inspect logs.
- **Isolate parallel writes:** Only spawn parallel `worker` subagents if their target file sets are 100% disjoint. If tasks share types, schemas, or utility files, update the shared contract sequentially in the main orchestrator first, then fan out.
- **Consolidate & Verify:** Wait for all parallel workers to return summaries, then run the project lint/test suite once from the orchestrator before reporting completion.

For Daymark, use Astra for focused reviews of data-loss risks, difficult design
choices, or persistent failures. Use separate build directories for parallel
verification and run one TestFX suite per desktop.
