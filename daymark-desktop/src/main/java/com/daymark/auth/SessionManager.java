package com.daymark.auth;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository;
import com.daymark.persistence.DesktopSessionRepository.Workspace;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/** Restores and maintains one desktop session. Calls must be serialized by the caller. */
public final class SessionManager implements AutoCloseable {
    private static final String SESSION_ONLY = "Sign-in will not survive a restart on this device.";
    private static final String RESTORE_UNAVAILABLE = "The OS credential store is unavailable. Sign in to open your tasks.";

    private final AccountWorkspaceService workspaces;
    private final DesktopSessionRepository remembered;
    private final CredentialStore credentialStore;
    private final DeviceAuthClient client;
    private Workspace active;
    private RunCredentials credentials;

    public SessionManager(DatabaseManager db, AccountWorkspaceService workspaces,
                          CredentialStore credentialStore, DeviceAuthClient client) {
        this.workspaces = workspaces;
        this.remembered = new DesktopSessionRepository(db);
        this.credentialStore = credentialStore;
        this.client = client;
    }

    /** Access carries only the short-lived bearer token, and is absent while working offline. */
    public record Update(Workspace workspace, Account access, boolean canRenew, String notice, int retryAfterSeconds) {
        public Update(Workspace workspace, Account access, boolean canRenew, String notice) {
            this(workspace, access, canRenew, notice,
                    canRenew && access == null ? DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS : 0);
        }
    }

    public Update restore() {
        var saved = remembered.find();
        if (saved.isEmpty()) {
            return signedOut("");
        }
        Workspace workspace = saved.get();
        Optional<String> token;
        try {
            token = credentialStore.load(workspace.origin(), workspace.accountId());
        } catch (CredentialStoreException unavailable) {
            return signedOut(RESTORE_UNAVAILABLE);
        }
        if (token.isEmpty()) {
            remembered.clear();
            return signedOut("");
        }
        credentials = new RunCredentials();
        credentials.token = token.get();
        active = workspace;
        return update(null);
    }

    public Update signIn(String origin, Account account) {
        String normalizedOrigin = AccountWorkspaceService.normalizeOrigin(origin);
        long id = workspaces.openAccount(normalizedOrigin, account.id(), account.login());
        active = new Workspace(id, normalizedOrigin, account.id(), account.login());
        credentials = new RunCredentials();
        try {
            if (account.refreshToken() != null) {
                grants().save(normalizedOrigin, account);
            }
            if (credentials.persistent && credentials.token != null) {
                remembered.remember(id);
            } else {
                remembered.clear();
            }
            return update(account);
        } catch (IllegalStateException failure) {
            deleteGrant();
            throw failure;
        }
    }

    public Update renew() throws InterruptedException {
        if (active == null) {
            return signedOut("");
        }
        if (credentials.token == null) {
            return update(null);
        }
        boolean wasPersistent = credentials.persistent;
        try {
            return switch (grants().renew(active.origin(), active.accountId())) {
                case SignInGrants.RenewResult.Renewed renewed -> {
                    if (wasPersistent && !credentials.persistent) {
                        remembered.clear();
                    }
                    yield update(renewed.account());
                }
                case SignInGrants.RenewResult.SignedOut rejected -> {
                    if (rejected.grantCleared()) {
                        remembered.clearIfAccount(active.id());
                    }
                    reset();
                    yield signedOut(rejected.reason());
                }
                case SignInGrants.RenewResult.RetryLater retryLater ->
                        update(null, retryLater.retryAfterSeconds());
            };
        } catch (IOException unavailable) {
            return update(null, DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS);
        }
    }

    /** Clears local state before attempting best-effort remote revocation. */
    public void signOut(Runnable afterLocalCleanup) throws InterruptedException {
        if (active == null) {
            afterLocalCleanup.run();
            return;
        }
        Workspace workspace = active;
        SignInGrants currentGrants = grants();
        reset();
        try {
            remembered.clearIfAccount(workspace.id());
        } finally {
            currentGrants.signOut(workspace.origin(), workspace.accountId(), afterLocalCleanup);
        }
    }

    /** Drops a session after a local workspace failure without altering the server grant. */
    public void discard() {
        if (active != null) {
            try {
                remembered.clearIfAccount(active.id());
            } finally {
                deleteGrant();
            }
        }
    }

    private void deleteGrant() {
        credentials.delete(active.origin(), active.accountId());
        reset();
    }

    private void reset() {
        credentials = null;
        active = null;
    }

    private SignInGrants grants() {
        return new SignInGrants(credentials, client);
    }

    private Update update(Account account) {
        return update(account, 0);
    }

    private Update update(Account account, int retryAfterSeconds) {
        Account access = account == null ? null : new Account(account.token(), account.expiresAt(),
                account.id(), account.login());
        boolean canRenew = credentials.token != null;
        String notice = credentials.persistent && canRenew ? "" : SESSION_ONLY;
        int retry = canRenew && access == null
                ? Math.max(1, retryAfterSeconds > 0 ? retryAfterSeconds : DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS)
                : 0;
        return new Update(active, access, canRenew, notice, retry);
    }

    private static Update signedOut(String notice) {
        return new Update(null, null, false, notice);
    }

    @Override
    public void close() {
        reset();
        client.close();
    }

    /** Keeps the latest grant available for this run even if the credential store fails mid-rotation. */
    private final class RunCredentials implements CredentialStore {
        private String token;
        private boolean persistent = true;

        @Override
        public Optional<String> load(String origin, UUID accountId) {
            if (persistent) {
                try {
                    Optional<String> stored = credentialStore.load(origin, accountId);
                    token = stored.orElse(null);
                    return stored;
                } catch (CredentialStoreException unavailable) {
                    persistent = false;
                    return Optional.ofNullable(token);
                }
            }
            return Optional.ofNullable(token);
        }

        @Override
        public void save(String origin, UUID accountId, String refreshToken) {
            if (persistent) {
                try {
                    credentialStore.save(origin, accountId, refreshToken);
                } catch (CredentialStoreException unavailable) {
                    persistent = false;
                    delete(origin, accountId);
                }
            }
            token = refreshToken;
        }

        @Override
        public void delete(String origin, UUID accountId) {
            token = null;
            try {
                credentialStore.delete(origin, accountId);
            } catch (CredentialStoreException unavailable) {
                // The process copy is gone. The SQLite workspace selection is cleared separately.
            }
        }

        @Override
        public boolean deleteIfMatches(String origin, UUID accountId, String expectedToken) {
            if (expectedToken != null && expectedToken.equals(token)) {
                token = null;
            }
            try {
                return credentialStore.deleteIfMatches(origin, accountId, expectedToken);
            } catch (CredentialStoreException unavailable) {
                return true;
            }
        }
    }
}
