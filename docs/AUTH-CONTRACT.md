# Daymark GitHub device sign-in

Daymark uses the GitHub OAuth device grant for desktop sign-in. The desktop displays a user code and opens GitHub in the system browser. The Daymark server holds the device code, polls GitHub, and uses the resulting access token for GitHub's authenticated `GET /user`. Daymark requests zero GitHub scopes and accepts only the empty scope set. The desktop receives a Daymark token. [GitHub device flow](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/authorizing-oauth-apps#device-flow) · [Authenticated user endpoint](https://docs.github.com/en/rest/users/users#get-the-authenticated-user)

## HTTP contract

Paths are relative to `/api/v1/auth/github/device`. Send an empty request body. Responses use `Cache-Control: no-store`. JSON errors use the task API's `{code, message}` shape.

| Request | Success response |
| --- | --- |
| `POST /sessions` | `201` with UUID `session_id`, Base64url `session_secret`, `user_code`, `verification_uri`, UTC `expires_at`, and integer `poll_after_seconds`. |
| `POST /sessions/{id}/poll` | `202` with `status: "pending"` and `poll_after_seconds`, or a one-time `200` with `access_token`, `token_type: "Bearer"`, `expires_in: 900`, Base64url `refresh_token`, and `account: {id, github_login}`. The `account.id` is a Daymark UUID. |
| `DELETE /sessions/{id}` | `204` on cancellation and on another cancellation of the same recently cancelled session. |

Send `Authorization: DeviceSession <session_secret>` for poll and cancel. The GitHub verification page uses the separate `user_code`. The only verification URL is `https://github.com/login/device`. Start sign-in in the desktop and enter the code displayed on the device in front of you. A code received from someone else can authorize their device. [Device authorization security guidance](https://www.rfc-editor.org/rfc/rfc8628.html#section-5.4)

| Status | Client action |
| --- | --- |
| `400 unexpected_body` | Send an empty body. |
| `400 invalid_client_address` | Check that the deployed router supplies a valid client IP address on every device sign-in request. |
| `401 invalid_login_session` | Start again. Unknown IDs and missing or incorrect proof share this response and `WWW-Authenticate: DeviceSession`. |
| `403 account_not_allowed` | Use an enrolled GitHub account. |
| `403 browser_origin_denied` | Start the flow from the desktop client. |
| `410 login_expired`, `login_denied`, `login_cancelled`, `login_consumed`, `login_failed` | Start a new attempt after an ended session. |
| `429 poll_limited` | Wait at least the number of seconds in `Retry-After`. |
| `503 temporarily_unavailable` | Wait for `Retry-After` and retry while the session is valid. |
| `502 restart_required` | Start a fresh attempt. GitHub might already have redeemed the device code. |
| `502 sign_in_interrupted` | Start a fresh attempt. A response from GitHub was lost, and GitHub may have completed sign-in before the device code expired. |

An attempt expires at the earlier of GitHub's limit and ten minutes. The server serializes polling per attempt, enforces GitHub's interval with a five-second floor, and honors `slow_down`. It admits three starts per minute per source address and twenty globally, with up to 100 pending sessions and ten requests doing upstream sign-in work at a time. Other auth requests share a 60-per-minute per-source limit. Terminal outcomes remain available for one minute. The server retains only a SHA-256 digest of the 256-bit session secret. Cancelling or expiring an attempt before completion prevents token delivery. A lost `200` or server restart requires a fresh attempt. GitHub browser codes have their own expiry.

### Rotating sign-in grants

Paths are relative to `/api/v1/auth`. Send an empty request body and `Authorization: DeviceGrant <refresh_token>`. Responses use `Cache-Control: no-store`.

| Request | Success response |
| --- | --- |
| `POST /token` | `200` with `access_token`, `token_type: "Bearer"`, `expires_in: 900`, rotated Base64url `refresh_token`, and `account: {id, github_login}`. |
| `POST /sign-out` | `204` on revocation and idempotently for already-revoked or unknown grants. |

| Status | Client action |
| --- | --- |
| `400 unexpected_body` | Send an empty body. |
| `400 invalid_client_address` | Check that the deployed router supplies a valid client IP address. |
| `401 invalid_grant` | Sign in again. Malformed, unknown, revoked, and reused grants share this response and `WWW-Authenticate: DeviceGrant`. |
| `403 account_not_allowed` | Account is no longer permitted (`POST /token`); all grant families for the account are revoked. |
| `403 browser_origin_denied` | Use the desktop client. |
| `429 rate_limited` | Wait at least the number of seconds in `Retry-After` (shares the 60-per-minute per-source auth limit). |
| `503 storage_unavailable` | Retry later without discarding the stored grant. |
| `500 token_error`, `storage_error` | Retry later without discarding the stored grant. |

A sign-in grant starts a new grant family at device sign-in completion and has no idle or absolute expiry; it ends only by explicit sign-out, revocation, reuse detection, or the account no longer being allowed. The server stores only a 32-byte SHA-256 digest of each 256-bit `refresh_token`. Each `POST /token` call atomically marks the presented live grant replaced and inserts a successor in the same family. Presenting a grant replaced within the last 60 seconds whose successor has not yet been used revokes the unused successor and mints a fresh successor once so only the most recently returned token remains live (lost-response retry). Presenting any other replaced grant—after 60 seconds, after its successor was used, or on a second retry—revokes the entire grant family and returns `401 invalid_grant`.

## Account and token lifecycle

GitHub's durable numeric ID uniquely maps to a server-generated Daymark UUID. A username change only affects the display label. Flyway V2 preserves existing counter UUIDs and all linked task data. Legacy accounts stay unlinked until ownership is verified through a separate process. Drain V1 writers before applying V2.

Use `Authorization: Bearer <access_token>` for the five [task and change routes](API-CONTRACT.md). Daymark signs RS256 JWTs with a dedicated RSA key. The issuer is the configured API origin, the audience is that origin plus `/api/v1`, and the subject is the canonical Daymark UUID. Tokens carry `iat`, `nbf`, `exp`, and a signing key ID. The verifier pins the algorithm and configured local keys, checks the exact issuer and audience, and allows 30 seconds of clock skew.

The desktop stores the rotating `refresh_token` in the OS credential store (service `"Daymark"`, key `<normalized origin>|<account UUID>`) and keeps short-lived access tokens in memory. The SQLite `desktop_session` row contains only a reference to the account workspace. A single-instance OS file lock (`daymark.lock` in the app-data directory) prevents two desktop processes from opening the same profile concurrently and racing on grant rotation; a second launch shows a short message and exits without touching SQLite or the credential store. At startup, a readable saved grant opens that workspace immediately, even offline, before the app renews in the background. Before each persistent renewal, the desktop reloads the current grant from the credential store, and it also renews quietly at access-token expiry. On `429` or `503` renewal responses, the desktop leaves the stored grant and workspace in place and schedules the next attempt no sooner than the `Retry-After` header delay (defaulting to 30 seconds when absent or invalid); transport errors likewise retry after 30 seconds.

The desktop saves the rotated `refresh_token` to the OS credential store before using the new access token. If the store cannot save the grant, the app keeps it in memory for the current run and shows a notice. Explicit sign-out invalidates and hides the workspace immediately on the UI thread, then clears the workspace selection, deletes the local grant, and attempts server revocation in order in the background. If the app signs out offline, the server grant remains valid until revoked. Renewal rejected with `401` or `403` invalidates and hides the workspace, clears the stored credential and `desktop_session` only if they still match the rejected grant and account, and shows the reason. Both paths return to the home page and keep local tasks and queued edits. A copied bearer token remains valid through expiry and permitted clock skew. Every task belongs to a signed-in Daymark account. The desktop uses the access token for both [outbound delivery and the inbound change feed](SYNC-CONTRACT.md#desktop-sync-worker-and-status).

For rotation, add the next public key to the verification ring before making its key ID and private key active. Keep the old public key until the last old token's expiry plus clock skew. Remove a compromised key immediately. Deploys that restart the process discard pending attempts.

## Local development

1. In GitHub Developer settings, register a dedicated **Daymark Development** OAuth app. Use a public-safe homepage and an exact, inert loopback callback such as `http://127.0.0.1:8080/unused-oauth-callback`. Enable **Device Flow** and keep expiring user access tokens enabled. The callback entry is registration metadata for this flow. Use designated test accounts. [GitHub OAuth app registration](https://docs.github.com/en/apps/oauth-apps/building-oauth-apps/creating-an-oauth-app)
2. Configure a disposable PostgreSQL database and cursor key ring as described in the [README](../README.md#local-server). Generate a dedicated RSA key of at least 2048 bits. Encode its PKCS#8 DER private key and X.509 SubjectPublicKeyInfo DER public key in standard Base64. Store the private key in a protected local file or secret manager. Supply the following settings through Spring Boot external configuration, keeping real values outside the checkout.

   ```properties
   daymark.auth.enabled=true
   daymark.auth.environment=local
   daymark.auth.github-client-id=<development OAuth client ID>
   daymark.auth.issuer=http://127.0.0.1:8080
   daymark.auth.active-key-id=dev-1
   daymark.auth.private-key=${DAYMARK_JWT_PRIVATE_KEY}
   daymark.auth.public-keys.dev-1=${DAYMARK_JWT_PUBLIC_KEY}
   # Optional comma-separated durable numeric IDs for additional local restriction.
   # daymark.auth.allowed-github-ids=123,456
   ```

3. Start the server on loopback and choose **Account → Sign in with GitHub** in the desktop. The desktop defaults to `http://127.0.0.1:8080`. Use the `daymark.api-origin` JVM system property to select a different origin. The desktop accepts only HTTPS or literal loopback HTTP. Confirm the GitHub app name and account in the browser and verify that two test accounts receive distinct Daymark IDs. No GitHub client secret is needed.

## Deployment gates

- Auth is disabled by default and the decoder rejects every token. Set `daymark.auth.environment=deployed` for restricted staging. That mode requires authentication, an HTTPS issuer, and a GitHub ID allowlist. Enabled authentication requires validated Flyway migrations through at least V3, no pending migrations, the `public.accounts` and `public.device_grants` tables, and a working signing key pair. Keep each environment's database, GitHub OAuth app, cursor keys, and token keys separate.
- By default, `daymark.ingress.trusted-hops=0` requires a loopback listener and uses the socket peer for sign-in limits. Set `daymark.ingress.trusted-hops=1` only in deployed mode and only when all traffic reaches the listener through a single trusted TLS router. This permits a non-loopback bind such as `server.address=0.0.0.0`. Keep `server.forward-headers-strategy=none` in both modes.
- The Heroku router appends the IP address it sees to the right of any existing `X-Forwarded-For` entries. For sign-in limits in trusted-hop mode, Daymark uses only the right-most entry of a single `X-Forwarded-For` header line and requires an IPv4 or IPv6 literal. A missing header, more than one header line, or an invalid address returns `400 invalid_client_address`. [Heroku routing headers](https://devcenter.heroku.com/articles/http-routing#heroku-headers)
- Account resolution during sign-in uses a 2-second lock timeout, a 3-second statement timeout and a 5-second transaction timeout. These do not bound waiting for a pool connection or a hung network socket. In deployed mode, also set `spring.datasource.hikari.connection-timeout=3000` and a pgJDBC `socketTimeout` (for example `socketTimeout=10` in the JDBC URL) so a stalled database cannot hold all four account-resolution slots.
- The Heroku staging runbook applies these gates: [HEROKU-STAGING.md](HEROKU-STAGING.md).
- Run one backend instance until deployments share sign-in attempt state and rate limits. Keep credentials and auth payloads out of proxy logs, tracing, and error reports.
- Done: the legacy year-zero receipt replay defect was fixed before deployment. [Issue #21](https://github.com/Siddhartha231/TaskManager/issues/21), PR #24
- Done: the desktop shares the `0001-01-01` through `9999-12-31` date rule, which synchronization requires. [Issue #22](https://github.com/Siddhartha231/TaskManager/issues/22), PR #28

## Manual verification before staging

Run these checks manually before promoting to restricted staging and record the results in the PR without user codes, tokens, or secrets:

- [ ] On loopback with the real GitHub OAuth app and a test GitHub account, confirm the GitHub consent screen displays the expected app name and zero requested scopes.
- [ ] Sign in with two distinct GitHub accounts and confirm they receive distinct Daymark account UUIDs.
- [ ] Restart the server, sign in again with the same GitHub account, and confirm it receives the same Daymark account UUID.
- [ ] Deny authorization on GitHub and let a user code expire; confirm both flows end cleanly with the expected terminal state.
- [ ] Sign in from the installed desktop app against an HTTPS origin and confirm the session completes cleanly.

### Windows Credential Manager manual checklist

Packaged/native OS credential-store verification is manual (excluded from automated runs):

- [ ] **Save:** Sign in on Windows and confirm Windows Credential Manager lists a generic credential for `Daymark` (`<normalized origin>|<account UUID>`).
- [ ] **Restart offline:** Stop the server (or disconnect the network), relaunch Daymark, and confirm it opens the saved account workspace immediately without deleting the stored credential.
- [ ] **Rotate:** Reconnect the server, allow/trigger token renewal, confirm the stored credential updates to the rotated grant, and confirm a subsequent restart still opens the workspace.
- [ ] **Sign-out deletes:** Choose **Account → Sign out** and confirm the `Daymark` entry is removed from Windows Credential Manager while local tasks remain intact in SQLite.
