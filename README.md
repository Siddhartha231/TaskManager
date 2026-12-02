# Daymark

[![CI](https://github.com/Siddhartha231/TaskManager/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/Siddhartha231/TaskManager/actions/workflows/ci.yml)

A simple desktop task manager I built with JavaFX and SQLite. I originally had a console
version of this and wanted to turn it into a real GUI app while practicing a layered
architecture inspired by a systems design class.

Built with Java 21, JavaFX, SQLite (JDBC), Maven, JUnit 5 and TestFX.

## Download

Download the latest stable Daymark release from the [latest release page](https://github.com/Siddhartha231/TaskManager/releases/latest).
The [release candidate](https://github.com/Siddhartha231/TaskManager/releases/tag/v1.0.0-rc.1) is a historical prerelease.
The current release, v1.0.1, is the local-only desktop app from before accounts and sync. GitHub
sign-in, sync and the other account features described below are on `main`; run them
[from source](#running-from-source) until a new release is published.
Each ZIP includes Daymark, its dependencies, and Java 21. Maven is only needed
when building from source. Download the ZIP and its matching `.zip.sha256` file
for your system, verify the checksum, then extract the entire ZIP locally.

| Target OS | ZIP filename ends in | Launch after extraction |
|---|---|---|
| Windows 11 x64 | `-windows-x64.zip` | Open `Daymark\Daymark.exe`. |
| macOS 15 Apple Silicon (arm64) | `-macos-arm64.zip` | Open `Daymark.app` in Finder. |
| Ubuntu 24.04 x64 | `-linux-x64.zip` | Run `./Daymark/bin/Daymark` from a graphical session. |

Intel Macs and ARM PCs running Windows or Linux are outside this release matrix.
On Ubuntu, use an extractor such as `unzip` that preserves executable
permissions and links. Daymark needs a graphical desktop and the native
GTK 3, OpenGL, ALSA, and X11 libraries. On a minimal Ubuntu 24.04 installation,
install `libgtk-3-0t64 libgl1 libasound2t64 libxtst6 libxrender1 libxi6`
from the system package manager.

On Windows, run `Get-FileHash -Algorithm SHA256 <zip-file>` in PowerShell
and compare the printed hash with the value in the matching checksum file.
On macOS, run `shasum -a 256 -c <checksum-file>` from the directory containing
both files. On Ubuntu, run `sha256sum -c <checksum-file>` from that directory.
Windows may show a SmartScreen warning for the unsigned package. macOS may
show a Gatekeeper warning because the app lacks Developer ID signing and
notarization. If the hash differs or your operating system blocks the app,
stop and check with the maintainer. Keep operating-system protections enabled.

| Light | Dark |
|---|---|
| ![Daymark in light mode](docs/screenshots/light.png) | ![Daymark in dark mode](docs/screenshots/dark.png) |

## What it does

- Sign in with GitHub to open your Daymark account's tasks. Restarting Daymark reopens the same workspace, even offline, while access-token renewal runs in the background (honoring `Retry-After` on `429`/`503` responses, defaulting to 30 seconds). Sign out hides the workspace immediately, deletes the local grant, and returns you to the home page while keeping your local tasks and queued edits for the next sign-in. If the OS credential store is unavailable, Daymark tells you that sign-in lasts only for the current run. A single-instance lock (`daymark.lock` in the app-data directory) prevents two desktop windows from opening the same profile concurrently; a second launch exits with a message without modifying the database or credentials.
- Daymark sends queued edits and receives changes from other devices while your account workspace is open. It checks for incoming changes every 30 seconds while idle. **Synced** means Daymark has usable access, has caught up with the change feed, and has an empty outbox. Use **Account → Sync Now** to send and receive changes, and **Sync Details** to see why an operation failed or receiving changes paused.
- Separate task lists and outboxes per account and server origin on the same computer
- Create, edit and delete tasks in your signed-in account
- Due dates anywhere from `0001-01-01` through `9999-12-31`, the same range the Daymark API
  accepts, so a task saved here can always be synced
- Mark tasks done / undone
- Switch between Today (due today or overdue), All Tasks and Completed
- Filter by priority and search by text
- Overdue tasks show up in red
- Quick add: type a whole task on one line, like `essay due fri !high`
- Repeating tasks (daily, weekly, monthly) - finishing one queues the completion and creates one local next occurrence using the deterministic UUIDv5 ID; its next date counts from your local today, which the completion sends to the server
- A due date before today asks whether it is a past task you forgot to add before saving it (CSV import never asks)
- Choose the time zone that decides "today" on this computer (View > Time Zone...); it is saved per device and shown at the bottom right
- Undo for delete
- Keyboard shortcuts for everything (press F1 in the app for the list)
- Import and export tasks as CSV, and export due dates as an `.ics` calendar file
- Light and dark theme (View > Dark Mode), and it remembers which one you picked
- Everything is saved to a local SQLite file so it persists between runs

Daymark reopens your signed-in workspace automatically, so it is not a privacy boundary between
people who share one operating-system account. Anyone who can use your OS account can open
Daymark and see and edit your tasks while you stay signed in. Sign out on a shared account.

## Quick add

Type into the box at the top and press Enter. Anything it doesn't recognize just stays
in the title.

| You type | You get |
|---|---|
| `essay due fri !high` | "essay", due this Friday, high priority |
| `call mom due tomorrow` | "call mom", due tomorrow |
| `pay rent due 12/1 every month` | "pay rent", due Dec 1, repeats monthly |
| `water plants every day !low` | "water plants", due today, repeats daily, low priority |

- Priority: `!high`, `!medium`, `!low` (or `!h`, `!m`, `!l`). Medium if you leave it out.
- Due date: `due today`, `due tomorrow`, `due fri`, `due next week`, `due in 3 days`,
  `due 2026-03-14`, `due 3/14`, `due mar 14`
- Repeating: `every day`, `every week`, `every month`, `every fri`

## Keyboard shortcuts

On a Mac use Cmd instead of Ctrl.

| Keys | What it does |
|---|---|
| Ctrl+N | New task |
| Ctrl+L | Jump to quick add |
| Ctrl+E, or Enter in the list | Edit the selected task |
| Ctrl+D, or Space in the list | Mark done / undone |
| Delete in the list | Delete the selected task |
| Ctrl+Z | Undo the last delete |
| Ctrl+F | Search (Esc clears it) |
| Ctrl+1 / 2 / 3 | Today / All Tasks / Completed |
| Ctrl+Shift+D | Dark mode on / off |
| Ctrl+I | Import CSV |
| Ctrl+S | Export CSV |
| Ctrl+Shift+S | Export calendar (.ics) |
| F1 | Show this list |

## Import and export

- **Import CSV** creates new tasks in the signed-in account and queues them for sync.
  The file needs a header row with a `title` column. The `description`, `due_date`,
  `priority`, `repeats`, `done` and `created_at` columns are optional.
  Rows with an invalid title or a recognizable due date outside `0001-01-01` through
  `9999-12-31` are skipped. The status line shows the count, and **Import Details** lists
  each skipped data row and its reason. Unparseable date text is imported as a blank due date.
- **Export CSV** writes every task to a file you can open in Excel or Google Sheets.
- **Export Calendar** writes a `.ics` file that Google Calendar, Outlook and Apple Calendar
  can import. Unfinished tasks with due dates become all-day events, and repeating
  tasks become repeating events. The file is a one-time copy.

## Running from source

To run from source, use JDK 21 and Maven.

```
mvn -pl daymark-desktop -am -DskipTests install
mvn -f daymark-desktop/pom.xml javafx:run
```

Daymark stores its database at `%LOCALAPPDATA%\Daymark\daymark.db` on Windows
(falling back to `~\AppData\Local\Daymark\daymark.db`),
`~/Library/Application Support/Daymark/daymark.db` on macOS, and
`$XDG_DATA_HOME/daymark/daymark.db` on Linux when that variable is an absolute
path (otherwise `~/.local/share/daymark/daymark.db`).

Every task belongs to a signed-in Daymark account. Daymark acquires an OS file lock at `daymark.lock` in the same app-data directory before opening `daymark.db` or credentials, and initializes a missing
or empty database. If the file has an older or unknown schema, startup reports
an error and leaves the file untouched. See the [Windows Credential Manager manual checklist](docs/AUTH-CONTRACT.md#windows-credential-manager-manual-checklist) for manual native keyring verification steps.

## Building application images from source

The root Maven reactor contains `daymark-core`, `daymark-desktop`, and `daymark-server`.
Developers can use `mvn -Ddaymark.desktop-only -pl daymark-desktop -am package` to stage the application JAR
and runtime dependencies in `daymark-desktop/target/package-input/`. On a native
macOS or Linux build host, run `bash scripts/package-unix.sh` with JDK 21 in
`JAVA_HOME` to make an image in `target/dist/`. On Windows, use the app-image
command below.

## Windows package

With JDK 21 in `JAVA_HOME`, Maven, and WiX Toolset 3 on `PATH`, run
`./scripts/package-windows.ps1 -Type msi` from PowerShell. The installer goes into
`target/dist/`. Use `-Type app-image` to build a self-contained launcher without WiX.
The smoke script runs the launcher against temporary profiles and SQLite fixtures.
It checks that Daymark creates and reopens the same app-data database when the
working directory changes, and refuses an older database without changing it.

```powershell
./scripts/package-windows.ps1 -Type app-image
./scripts/smoke-windows.ps1 -Launcher target/dist/Daymark/Daymark.exe
```

### Offline Windows packaging

While online, run the desktop package lifecycle from the repository root on the
Windows machine that will build the package. This resolves the desktop
dependencies and the Maven plugins used by the packaging script.

```powershell
mvn --batch-mode --no-transfer-progress '-Ddaymark.desktop-only' -pl daymark-desktop -am '-DskipTests' package
```

Use the same checkout, Java 21, Maven settings, and local Maven repository when
packaging offline. Run the preparation again after build or dependency changes.
For an MSI, keep WiX Toolset 3 on `PATH`.

```powershell
./scripts/package-windows.ps1 -Type msi -Offline
./scripts/package-windows.ps1 -Type app-image -Offline
```

The packaging scripts use the desktop-only reactor, which contains core and
desktop. Regular Maven verification includes the server.

## Local server

Build the Spring Boot 4.2.0 server with Java 21 and Maven. Unit tests do not
require Docker; `verify` also runs PostgreSQL integration tests and requires a
working Docker daemon for Testcontainers.

```sh
mvn -pl daymark-server -am test
mvn -pl daymark-server -am verify
```

To run the server, provide an external PostgreSQL database and a durable cursor
signing key ring. Generate a fresh secret locally and store it securely:

```sh
export SPRING_DATASOURCE_URL='jdbc:postgresql://localhost:5432/daymark'
export SPRING_DATASOURCE_USERNAME='<database-user>'
export SPRING_DATASOURCE_PASSWORD='<database-password>'
KEY=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
export SPRING_APPLICATION_JSON="{\"daymark\":{\"cursors\":{\"active-key-id\":\"local-1\",\"keys\":{\"local-1\":\"$KEY\"}}}}"
java -jar daymark-server/target/daymark-server-1.0.1.jar
```

Persist the generated key securely across restarts and deployments: replacing it
invalidates existing cursors. Keys must encode at least 32 random bytes using
URL-safe unpadded Base64. For rotation, add a new key under a new key ID, set
`active-key-id` to that ID, and retain prior keys while their cursors remain valid.

The server listens on `127.0.0.1:8080` and applies Flyway migrations to the
configured PostgreSQL database. Enable authentication to try **Account → Sign in
with GitHub** from the desktop. The default decoder rejects all task and change
requests. Integration tests use signed Daymark tokens and synthetic data in
disposable PostgreSQL. [Sign-in and configuration](docs/AUTH-CONTRACT.md) · [Task API contract](docs/API-CONTRACT.md)

Open Swagger UI at `http://127.0.0.1:8080/swagger-ui.html` or fetch the OpenAPI 3.1
JSON at `http://127.0.0.1:8080/v3/api-docs`. The documentation is readable without
signing in. Task and change requests still require a Daymark bearer token. Use the
desktop client for GitHub device sign-in, which has its own session proof and
rejects browser-origin requests.

### Heroku staging

The restricted staging deployment (one Basic dyno, Essential-0 Postgres, release-phase
Flyway migrations, the `heroku` profile and the **Deploy Heroku staging** workflow, which runs on every merge to `main`) is
described in [docs/HEROKU-STAGING.md](docs/HEROKU-STAGING.md), with its config vars,
verification commands, rollback steps and cost inventory.

### Server error monitoring

The server uses the Sentry Spring Boot 4 starter. Monitoring requires both
`DAYMARK_MONITORING_ENABLED=true` and a nonempty HTTPS `SENTRY_DSN`. Set
`SENTRY_ENVIRONMENT` and `SENTRY_RELEASE` externally as well. Maven's unit and
integration test processes disable outbound Sentry events even when those settings
are present.

The server sends exception types, Daymark stack locations, deployment identifiers,
and a fixed source tag. Request and user data, exception messages, credentials,
database queries, task contents, attachments, and breadcrumbs are dropped. Sentry
logging, tracing, metrics, and profiling are disabled. Ordinary validation, invalid
credentials, access denial, and expected device sign-in outcomes are filtered.

#### Verify locally

Use Java 21, Maven, and a disposable PostgreSQL instance. From the repository root,
build the server and start PostgreSQL. The shell variables below are for this
disposable instance.

```bash
mvn --batch-mode --no-transfer-progress -pl daymark-server -am package
export SPRING_DATASOURCE_USERNAME=daymark_verify
export SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 24)"
db=$(docker run --rm -d -p 127.0.0.1::5432 \
  -e POSTGRES_DB=daymark_verify \
  -e "POSTGRES_USER=$SPRING_DATASOURCE_USERNAME" \
  -e "POSTGRES_PASSWORD=$SPRING_DATASOURCE_PASSWORD" postgres:18.7)
until docker exec "$db" pg_isready -h 127.0.0.1 -U "$SPRING_DATASOURCE_USERNAME"; do sleep 1; done
export SPRING_DATASOURCE_URL="jdbc:postgresql://$(docker port "$db" 5432/tcp)/daymark_verify"
cursor_key=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
export SPRING_APPLICATION_JSON="{\"daymark\":{\"cursors\":{\"active-key-id\":\"verify\",\"keys\":{\"verify\":\"$cursor_key\"}}}}"
```

Supply the `daymark-server` project's ingest DSN through your environment or enter
it at the shell prompt below. Keep it outside the checkout.

```bash
read -rsp 'Sentry ingest DSN: ' SENTRY_DSN; printf '\n'
export SENTRY_DSN
export DAYMARK_MONITORING_ENABLED=true
export SENTRY_ENVIRONMENT=local
export SENTRY_RELEASE="daymark@$(git rev-parse HEAD)"
java -jar daymark-server/target/daymark-server-1.0.1.jar \
  --server.address=127.0.0.1 --server.port=0 --daymark.auth.enabled=false \
  --daymark.auth.environment=local --daymark.ingress.trusted-hops=0 \
  --daymark.monitoring.verify-local=true
```

The opt-in startup check runs once per process, after the loopback server starts.
It logs `Sentry ingest accepted synthetic Daymark event` and the event ID only
after the ingest endpoint returns HTTP 200. In Sentry, find that event and confirm
`environment=local`, the build's release, `failure_source=LOCAL_VERIFICATION`,
and the absence of request data, user data, breadcrumbs, and attachments. Stop the
server and run `docker stop "$db"` when finished. Omit the verification flag for
ordinary runs.

## Tests

```
mvn test
```

Run `mvn test` for the full suite. The UI tests open a real JavaFX window, so on Linux
they need a display server and window manager (CI runs them in Xvfb with Openbox).
The GitHub Actions workflow runs the full suite on Ubuntu 24.04 with JDK 21 and builds,
installs, and smoke-tests a Windows MSI on a fresh Windows 2025 runner. Test and Maven
dependency reports and the MSI are uploaded as workflow artifacts. Per-module reports are in
`<module>/target/surefire-reports/`, `<module>/target/failsafe-reports/`,
`<module>/target/dependency-tree.txt`, and
`<module>/target/site/jacoco/index.html` after `mvn verify`.

There are tests for every layer:

- **Domain** - `TaskTest` and `RecurrenceTest` check overdue logic, that the `with...()`
  methods return copies, and next-due-date math (including a monthly task on the 31st).
  `TaskValidationTest` covers the shared due-date range, `0001-01-01` through `9999-12-31`,
  including both boundaries, leap days and the dates just outside it.
- **Persistence** - `SQLiteTaskRepositoryTest` runs against account-scoped SQLite.
  `DatabaseManagerTest` covers fresh databases, required account ownership and schema refusal.
  `DatabaseStartupTest` verifies that startup refuses an older database without changing
  it and reopens a current database from a different working directory.
- **Service** - `TaskServiceTest` runs on `InMemoryTaskRepository` instead of SQLite,
  with the date pinned so "today" and "this Friday" always mean the same thing, including a
  clock pinned to `9999-12-31` for completing a repeating task at the end of the supported range. `QuickAddParserTest` covers the quick add syntax,
  including words that only look like keywords and typed dates outside the range.
- **Import and export** - `CsvTasksTest` checks CSV parsing, date handling, and escaping.
  `IcsExporterTest` checks that the calendar file follows the format's rules.
- **UI** - `TaskWorkflowTest` uses TestFX to open the real window and click and type
  through it: adding, editing, deleting and undoing, quick add, keyboard shortcuts,
  dark mode and import/export. It goes through every layer down to the database and
  controls the mouse while it runs. `AccountControllerTest`, `DaymarkShellWiringTest`,
  `SessionCoordinatorTest` and `StaleSyncRefreshTest` cover sign-in, offline restore,
  sign-out and late sync callbacks after an account switch.
- **Sign-in and sync (desktop)** - `SessionManagerTest`, `CredentialStoreTest` and
  `DeviceAuthClientTest` cover grant rotation, rejected renewal and device-flow outcomes.
  `SyncingTaskRepositoryTest`, `SQLiteOutboxTest`, `AtomicityDurabilityVerificationTest`,
  `RemoteChangeApplierTest` and `OutboundSyncEngineTest` cover the outbox, retries, pulls,
  conflicts and the sync status. `SingleInstanceLockTest` covers the profile lock.
- **Server** - unit tests such as `TaskMutationServiceTest`, `DaymarkTokensTest` and
  `SentryErrorReporterTest` run without Docker. The `*IT` classes run against real PostgreSQL
  in Testcontainers during `mvn verify`: the API contract, account isolation, sign-in and grant
  rotation, receipts and replays, release migrations and the Heroku profile.
- **Two-client convergence** - `DesktopSyncConvergenceIT`, `DesktopAccountIsolationIT` and
  `DesktopLostReceiptRestartIT` run real desktop sync code against the real server and
  PostgreSQL and check that clients end with identical task lists.

## Project structure

The Maven reactor has three modules: `daymark-core` (the shared `Task` model, recurrence,
validation, quick add and `.ics` export), `daymark-desktop` (the JavaFX app) and
`daymark-server` (the Spring Boot sync API). The desktop app is split into layers on purpose
to get some practice with it:

- `domain` - the `Task` record, `Priority` and `Recurrence` enums, `TaskValidation`, and `SuccessorIds` (deterministic UUIDv5 next-occurrence IDs), with no UI or database dependencies.
  Tasks are immutable, changing one means making a copy with `withTitle(...)` etc.
- `persistence` - `TaskRepository` is the interface the rest of the app uses.
  `DatabaseManager` opens the SQLite connection and runs `SQLiteSchemaMigration`.
  `SyncingTaskRepository` scopes tasks to a signed-in account and queues operations in `SQLiteOutbox`, while `AccountWorkspaceService` opens workspaces by account and server origin.
- `service` - `TaskService` has the validation rules (empty title, max length, due-date range etc.)
  and the mark done / undone logic, repeating tasks and undo. The UI only ever talks to
  this layer, and this layer only knows about `TaskRepository`, not SQLite.
  `QuickAddParser` turns a line of text into a task.
- `io` - `CsvTasks` reads and writes CSV, `IcsExporter` writes the calendar file. Both only
  deal with text, so they're tested without touching the disk.
- `auth` - `SessionManager` keeps the rotating sign-in grant in the OS credential store and
  renews access tokens; `DeviceAuthClient` talks to the server's device sign-in endpoints.
- `sync` - `OutboundSyncEngine` sends the outbox, pulls the change feed and reports the sync status.
- `ui` - `DaymarkShell` switches between `HomePage` (signed-out view) and `TaskBrowser` (signed-in task list), `AccountController` runs GitHub device sign-in, `TaskEditor` is the add/edit dialog, and `Theme` switches between light and dark. All the styling is in `daymark.css`, where each theme is just a set of color variables.
- `app` - `DaymarkApplication` just wires everything together and starts JavaFX

## Roadmap

Daymark follows a phased scale-up plan. Phase 0 (CI, coverage and the v1.0.1 release) is
complete and [accepted](docs/PHASE-0-ACCEPTANCE.md). Phase 1 (the Spring Boot API on PostgreSQL, deployed to restricted Heroku staging)
and Phase 2 (GitHub sign-in and offline-first sync) are built; Sentry on staging is still to be
switched on. Next come a React web companion, a live calendar feed with reminders, and
production hardening.
