# Heroku staging

This is the plan and runbook for a restricted Daymark API staging deployment on Heroku. It runs
the existing Spring Boot server (`daymark-server`, which bundles `daymark-core`) on Java 21, with
one Basic web dyno and one Essential-0 Heroku Postgres database.

> **Status: not provisioned.** Nothing in this document has been created on Heroku or GitHub.
> The account owner must approve the billing check in [Cost inventory](#cost-inventory) before
> anyone runs a command marked **paid** or **changes an external account**.

Heroku facts below were checked against the Heroku Dev Center and pricing pages on 2026-12-02.
Re-check them before provisioning, because prices and limits change.

## Deployment approach

Four ways exist to run this Maven multi-module server on Heroku today.

| Approach | How it builds | Reproducibility | Fit |
| --- | --- | --- | --- |
| **A. Git push or GitHub auto-deploy with the Java buildpack** | Heroku runs `./mvnw -B -DskipTests clean dependency:list install` (or its own Maven) on the whole reactor, then needs a Procfile pointing into `daymark-server/target`. | Medium. Heroku rebuilds from source with its own Maven, skips tests, and also builds the JavaFX desktop module. The deployed JAR is not the one CI tested. | Works, but couples the deploy to the root POM and the desktop build. |
| **B. CI-built JAR with the Heroku JVM Application Deployer** (recommended) | GitHub Actions runs the full suite, builds `daymark-server` with `-pl daymark-server -am`, and uploads only that JAR plus `Procfile` and `system.properties`. Heroku's `heroku/jvm` buildpack installs Java 21 and runs it. | High. Same commit, same Maven run as CI, a pinned deployer version checked by SHA-256, and the commit recorded in the slug. | Best match for a multi-module repo: the desktop module never reaches Heroku. |
| **C. Container Registry (`heroku container:push` or `heroku.yml`)** | A Dockerfile builds an image in CI. | High, but the image owns the JDK and its security updates. | More to maintain (base image, JVM memory flags) for no gain on a single JAR. |
| **D. Fir generation (Cloud Native Buildpacks)** | CNB builds. | High. | Not an option: Fir runs in Fir Private Spaces, and Heroku lists Common Runtime (where Basic dynos run) as "To Be Added" for Fir. |

**Recommendation: B.** It deploys the artifact built from the commit that just passed the full
Maven suite (including PostgreSQL integration tests), keeps the slug to one JAR, and needs no
Heroku-specific changes to the Maven build. Do not also connect Heroku's GitHub auto-deploy, or
approach A would overwrite B's releases.

## How a staging release runs

1. **Deploy Heroku staging** (`.github/workflows/deploy-staging.yml`) runs on every push to `main`,
   which includes each merged pull request, unless the push changes only Markdown files or `docs/`.
   It can also be started by hand from `main` in the Actions tab to redeploy. Deploys run one at a
   time (`concurrency: heroku-staging`); a newer deploy waiting in the queue replaces an older one
   that has not started. It reuses `ci.yml` for the full suite (Windows packaging skipped), then
   builds the server JAR and stages `daymark-server.jar`, `deploy/heroku/Procfile`,
   `deploy/heroku/system.properties` and a `DEPLOYED_COMMIT` file.
2. The deployer (version 4.0.15, SHA-256 pinned) uploads those files. Heroku's `heroku/jvm`
   buildpack installs the latest Java 21 patch (`java.runtime.version=21`).
3. **Release phase** runs `com.daymark.server.ReleaseMigrations` in a one-off dyno. It applies
   Flyway migrations with the server's own settings (`classpath:db/migration`, clean disabled,
   validate on migrate) and then runs the same `AuthSchemaGuard` checks as server startup. If it
   fails, Heroku does not deploy the release and the current release keeps running. Errors print
   only exception types and Flyway error codes, because the database URL can embed credentials.
4. The **web dyno** restarts with `-Dspring.profiles.active=heroku`. Startup runs Flyway again
   (a no-op), the auth schema guard, and the ingress guard. Basic dynos have no preboot, so each
   deploy has a short gap while the JVM starts.
5. The workflow waits for `GET /v3/api-docs` over HTTPS and checks that an unauthenticated
   `GET /api/v1/tasks` returns `401`.

### What the `heroku` profile sets

`daymark-server/src/main/resources/application-heroku.properties` holds only non-secret values:

| Setting | Value | Why |
| --- | --- | --- |
| `server.address` | `0.0.0.0` | The router reaches the dyno over the dyno network. |
| `server.port` | `${PORT}` | Heroku assigns the port. Startup fails if `PORT` is missing. |
| `daymark.ingress.trusted-hops` | `1` | The approved trusted-router mode: the Heroku router is the single TLS hop, and sign-in limits use the right-most `X-Forwarded-For` entry. |
| `server.forward-headers-strategy` | `none` | Required by the ingress guard in both modes. |
| `server.tomcat.keep-alive-timeout` | `95s` | Heroku keeps idle router connections for 90 seconds. |
| `daymark.auth.enabled` / `environment` | `true` / `deployed` | Deployed mode requires auth, an HTTPS issuer and a GitHub ID allowlist. |
| Hikari pool | 5 connections, 3 s connection timeout | Essential-0 allows 20 connections; the auth contract asks for a 3 s pool timeout. |
| pgJDBC | `sslmode=require`, `connectTimeout=5`, `socketTimeout=10` | Encrypted connection; a stalled database cannot hold the sign-in slots. |

`HerokuProfileTest` binds this profile against Heroku-style config vars and checks that a
missing allowlist, an `http://` issuer or a missing `PORT` stops startup.

## Config vars

Set these on the staging app. Every value is specific to staging. Never reuse the local
development OAuth app, signing keys or cursor keys.

| Config var | Example shape | Secret | Notes |
| --- | --- | --- | --- |
| `DATABASE_URL` | set by the add-on | yes | Attached by Heroku Postgres. The JVM buildpack derives `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` at dyno start. Do not set those yourself. |
| `DAYMARK_AUTH_GITHUBCLIENTID` | `Ov23li…` | no | Client ID of the **Daymark Staging** GitHub OAuth app. No client secret is used. |
| `DAYMARK_AUTH_ISSUER` | `https://<app>-<hash>.herokuapp.com` | no | Exact HTTPS origin from `heroku info`, no trailing slash or path. |
| `DAYMARK_AUTH_ALLOWEDGITHUBIDS` | `176526665` | no | Comma-separated numeric GitHub user IDs. Use IDs, not logins, because logins can be renamed. |
| `DAYMARK_AUTH_ACTIVEKEYID` | `stg1` | no | Lowercase letters and digits only (Heroku-style env names lowercase map keys). |
| `DAYMARK_AUTH_PRIVATEKEY` | Base64 PKCS#8 DER | **yes** | RSA, 3072 bits. |
| `DAYMARK_AUTH_PUBLICKEYS_STG1` | Base64 X.509 DER | no | One var per key ID in the verification ring. |
| `DAYMARK_CURSORS_ACTIVEKEYID` | `stg1` | no | Same naming rule. |
| `DAYMARK_CURSORS_KEYS_STG1` | 43-char Base64URL | **yes** | At least 32 random bytes, unpadded URL-safe Base64. |
| `DAYMARK_MONITORING_ENABLED` | `true` | no | Turns on Sentry only together with `SENTRY_DSN`. |
| `SENTRY_DSN` | `https://<key>@<org>.ingest.sentry.io/<project>` | **yes** | DSN of a dedicated staging Sentry project, from the Student Pack Sentry account, not the Heroku add-on. |
| `SENTRY_ENVIRONMENT` | `staging` | no | |

Do not set `SENTRY_RELEASE`: the Procfile sets it to `daymark-server@<commit>` from
`DEPLOYED_COMMIT`. Sentry stays sanitized as described in the
[README](../README.md#server-error-monitoring): exception types, Daymark stack frames, release,
environment and a fixed source tag only.

GitHub configuration for the workflow, on a `heroku-staging` environment restricted to `main`
with Leela as required reviewer:

| Name | Kind | Value |
| --- | --- | --- |
| `HEROKU_API_KEY` | environment secret | A dedicated, expiring Heroku authorization for CI |
| `HEROKU_STAGING_APP` | environment variable | The Heroku app name |
| `DAYMARK_STAGING_ORIGIN` | environment variable | Same value as `DAYMARK_AUTH_ISSUER` |

## One-time setup (only after authorization)

Commands use Bash (Git Bash or WSL on Windows) and the Heroku CLI. Replace `daymark-staging`
with the real app name. Keep generated key files outside the repository and delete them once the
values are stored.

1. **Claim the student offer** (changes an external account). Heroku requires a valid card on file
   to redeem it, and usage above $13 a month is charged to that card. After claiming, note the
   credit end date shown under Billing.
2. **Create the app** (changes an external account; free until a dyno or add-on exists):
   ```bash
   heroku apps:create daymark-staging --stack heroku-24 --region us
   heroku buildpacks:set heroku/jvm -a daymark-staging
   heroku info -a daymark-staging        # note "Web URL": this is the issuer
   ```
3. **Create the database** (**paid**, $5/month max):
   ```bash
   heroku addons:create heroku-postgresql:essential-0 -a daymark-staging
   heroku pg:wait -a daymark-staging
   heroku pg:backups:schedule DATABASE_URL --at '04:00 UTC' -a daymark-staging
   ```
4. **Register the staging GitHub OAuth app** (changes an external account): in GitHub Developer
   settings create **Daymark Staging**, homepage `https://<app>-<hash>.herokuapp.com`, an inert
   callback such as `https://<app>-<hash>.herokuapp.com/unused-oauth-callback`, enable **Device
   Flow**. Copy only the client ID.
5. **Generate staging keys** (local only):
   ```bash
   umask 077
   openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out jwt-stg1.pem
   heroku config:set -a daymark-staging \
     DAYMARK_AUTH_ACTIVEKEYID=stg1 \
     DAYMARK_AUTH_PRIVATEKEY="$(openssl pkcs8 -topk8 -nocrypt -in jwt-stg1.pem -outform DER | openssl base64 -A | tr -d '\r')" \
     DAYMARK_AUTH_PUBLICKEYS_STG1="$(openssl pkey -in jwt-stg1.pem -pubout -outform DER | openssl base64 -A | tr -d '\r')" \
     DAYMARK_CURSORS_ACTIVEKEYID=stg1 \
     DAYMARK_CURSORS_KEYS_STG1="$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\r\n')"
   heroku config:get DAYMARK_CURSORS_KEYS_STG1 -a daymark-staging | tr -d '\n' | wc -c   # 43
   ```
   The `tr -d '\r'` steps matter in Git Bash on Windows, where `openssl` can end its output with a
   carriage return that command substitution keeps. A cursor key with a stray `\r` makes the web
   dyno exit at startup with "Daymark cursor keys must be unpadded Base64URL with at least 32 bytes"
   while the release phase still succeeds. The check above must print `43`.
   Store `jwt-stg1.pem` in a password manager if you want a recoverable copy, then delete it.
6. **Set the remaining config vars**:
   ```bash
   heroku config:set -a daymark-staging \
     DAYMARK_AUTH_GITHUBCLIENTID='<staging client ID>' \
     DAYMARK_AUTH_ISSUER='https://<app>-<hash>.herokuapp.com' \
     DAYMARK_AUTH_ALLOWEDGITHUBIDS='176526665' \
     SENTRY_ENVIRONMENT=staging DAYMARK_MONITORING_ENABLED=true
   read -rsp 'Sentry staging DSN: ' dsn; printf '\n'
   heroku config:set -a daymark-staging SENTRY_DSN="$dsn"; unset dsn
   ```
   Confirm a numeric GitHub ID with `gh api users/<login> --jq .id`.
7. **Create the CI token and GitHub environment** (changes external accounts):
   ```bash
   heroku authorizations:create --description 'Daymark staging deploys' --expires-in 7776000
   ```
   Check the flags with `heroku authorizations:create --help` first. Save the token as the
   `HEROKU_API_KEY` secret on the `heroku-staging` environment, then add the two environment
   variables from the table above.
8. **First deploy** (**paid**, starts the $7/month Basic dyno): run **Deploy Heroku staging**
   from `main` in the Actions tab, then:
   ```bash
   heroku ps:type web=basic -a daymark-staging
   heroku ps:scale web=1 -a daymark-staging
   ```

## Verification

Run after every deploy. None of these print secrets.

```bash
APP=daymark-staging
ORIGIN=$(heroku config:get DAYMARK_AUTH_ISSUER -a "$APP")
heroku releases -a "$APP" -n 3                       # newest release succeeded, release phase passed
heroku releases:output -a "$APP"                    # "Daymark release migrations applied N migration(s); schema verified."
heroku ps -a "$APP"                                  # exactly one web.1, type Basic, state up
heroku addons -a "$APP"                              # only heroku-postgresql essential-0
heroku pg:info -a "$APP"                             # plan Essential-0, connections well under 20
heroku pg:psql -a "$APP" -c "SELECT version, success FROM flyway_schema_history ORDER BY installed_rank"
heroku run -a "$APP" -- 'test -n "$SPRING_DATASOURCE_URL" && echo datasource-derived'
curl -fsS -o /dev/null -w '%{http_code}\n' "$ORIGIN/v3/api-docs"        # 200
curl -sS  -o /dev/null -w '%{http_code}\n' "$ORIGIN/api/v1/tasks"        # 401
heroku logs -a "$APP" -n 200 | grep -Ei 'R14|R15|H10|H12|Exception' || echo 'no memory or crash errors'
```

Then complete the [manual verification before staging](AUTH-CONTRACT.md#manual-verification-before-staging)
checklist against the HTTPS origin, starting the desktop with `-Ddaymark.api-origin=$ORIGIN`:
an allowlisted account signs in, a non-allowlisted GitHub account is refused, and two desktops
sync the same account. For Sentry, trigger nothing in production code: confirm in the Sentry
project that no events arrive during normal use and that any event shows only the sanitized
fields.

## Rollback

| Situation | Action |
| --- | --- |
| Release phase failed | Nothing to roll back: Heroku kept the previous release. Read `heroku releases:output`, fix, redeploy. |
| New code misbehaves, schema unchanged | `heroku rollback v<previous> -a daymark-staging`. This restores the previous slug **and** config vars. It does not touch the database. |
| A bad config var change | `heroku rollback` to the release before the change, or `heroku config:set` the old value. A config change also runs the release phase. |
| A migration must be undone | Flyway migrations here are forward-only. Deploy a new forward migration, or restore the pre-deploy backup: `heroku pg:backups:capture` before risky deploys, then `heroku pg:backups:restore <backup-id> DATABASE_URL -a daymark-staging`. A restore **deletes all current data** in the database first. Essential-0 has no point-in-time rollback. |
| Leaked signing or cursor key | Add a new key ID (`stg2`), make it active, remove the leaked public key immediately (this signs everyone out), and redeploy. |
| Leaked CI token | `heroku authorizations:revoke <id>`, create a new one, update the secret. |
| Stop spending immediately | `heroku ps:scale web=0 -a daymark-staging` stops dyno charges and keeps data. The database keeps accruing $5/month until destroyed. |
| Tear down staging (destroys data, needs explicit approval) | `heroku pg:backups:capture` and download it, then `heroku addons:destroy heroku-postgresql -a daymark-staging` and `heroku apps:destroy daymark-staging`. Delete the GitHub OAuth app, the Actions environment and the Sentry project. |

## Cost inventory

Prices are the Heroku maximum per month. Heroku prorates dynos and add-ons to the second.

| Item | Plan | Max per month | Covered by student credit |
| --- | --- | --- | --- |
| Web dyno | Basic, 1 dyno, 512 MB, always on | $7.00 | yes |
| Database | Heroku Postgres Essential-0 (1 GB, 20 connections) | $5.00 | yes |
| Release phase and `heroku run` dynos | Basic rate, about $0.01/hour, billed by the second | a few cents | yes |
| TLS on `*.herokuapp.com`, router, logs (`heroku logs`) | included | $0 | n/a |
| Scheduled PGBackups (7 daily, 1 weekly kept) | included | $0 | n/a |
| Sentry | Student Pack account, not the Heroku add-on | $0 | n/a (third-party add-ons are **not** covered by the credit) |
| GitHub Actions | public repository, Linux runners | $0 | n/a |
| **Total** | | **$12.00 plus a few cents** | **$13.00 credit, about $1 headroom** |

Billing facts that matter for the decision:

- Heroku requires a card on file to redeem the GitHub student offer and charges it for usage
  above $13 in any month. Unused credit does not roll over. The program lasts 24 months
  ($312 total).
- Anything beyond this inventory is charged to the card: a second dyno, a bigger dyno or
  database, any third-party add-on (including the Heroku Sentry or logging add-ons), or a second
  app with its own database.
- Usage on the Billing tab updates nightly, and invoices arrive the month after use.
- After the credit ends, the same setup costs about $12 a month unless it is scaled to zero and
  the database is destroyed.

## Known limitations

- Basic dynos have no preboot: each deploy has a brief outage while the JVM starts.
- Essential-0 has 99.5% expected uptime, up to 4 hours of downtime a month, unannounced
  maintenance, no Postgres logs and no continuous protection; daily logical backups are the only
  recovery point.
- The `heroku` JVM default for Basic dynos is `-Xmx300m`. Watch `heroku logs` for `R14` memory
  warnings after sign-in and sync load.
- The server does not itself reject plain-HTTP requests that reach `http://<app>.herokuapp.com`.
  The issuer is HTTPS and the desktop accepts only HTTPS origins for non-loopback servers, so
  Daymark clients never send tokens over HTTP. Rejecting plain HTTP at the server would need a
  decision on trusting the router's `X-Forwarded-Proto` header.
- Run exactly one web dyno: sign-in attempt state and rate limits live in process memory.

Sources: [Heroku pricing](https://www.heroku.com/pricing/) ·
[Usage and billing](https://devcenter.heroku.com/articles/usage-and-billing) ·
[Dyno sizes](https://devcenter.heroku.com/articles/dyno-types) ·
[Heroku Postgres plans](https://devcenter.heroku.com/articles/heroku-postgres-plans) ·
[PGBackups](https://devcenter.heroku.com/articles/heroku-postgres-backups) ·
[Releases and rollback](https://devcenter.heroku.com/articles/releases) ·
[Release phase](https://devcenter.heroku.com/articles/release-phase) ·
[Java support](https://devcenter.heroku.com/articles/java-support) ·
[Java behavior](https://devcenter.heroku.com/articles/heroku-java-behavior) ·
[Connecting to databases from Java](https://devcenter.heroku.com/articles/connecting-to-relational-databases-on-heroku-with-java) ·
[HTTP routing](https://devcenter.heroku.com/articles/http-routing) ·
[Generations](https://devcenter.heroku.com/articles/generations) ·
[Heroku for GitHub Students](https://www.heroku.com/github-students) ·
[Heroku JVM Application Deployer](https://github.com/heroku/heroku-jvm-application-deployer)
