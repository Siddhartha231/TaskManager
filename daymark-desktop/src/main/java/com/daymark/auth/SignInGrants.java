package com.daymark.auth;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Coordinates persistent rotating sign-in grants between CredentialStore and DeviceAuthClient. */
public final class SignInGrants {
    private final CredentialStore store;
    private final DeviceAuthClient client;

    public SignInGrants(CredentialStore store, DeviceAuthClient client) {
        this.store = Objects.requireNonNull(store, "store");
        this.client = Objects.requireNonNull(client, "client");
    }

    public sealed interface RenewResult
            permits RenewResult.Renewed, RenewResult.SignedOut, RenewResult.RetryLater {
        record Renewed(DeviceAuthClient.Account account) implements RenewResult { }
        record SignedOut(String reason, boolean grantCleared) implements RenewResult {
            public SignedOut(String reason) {
                this(reason, true);
            }
        }
        record RetryLater(int retryAfterSeconds) implements RenewResult { }
    }

    public void save(String origin, DeviceAuthClient.Account account) {
        Objects.requireNonNull(account, "account");
        if (account.refreshToken() == null || account.refreshToken().isBlank()) {
            throw new IllegalArgumentException("Signed-in account does not carry a refresh token.");
        }
        store.save(origin, account.id(), account.refreshToken());
    }

    public void save(String origin, UUID accountId, String refreshToken) {
        store.save(origin, accountId, refreshToken);
    }

    public RenewResult renew(String origin, UUID accountId) throws IOException, InterruptedException {
        Optional<String> existing = store.load(origin, accountId);
        if (existing.isEmpty()) {
            return new RenewResult.SignedOut("No saved Daymark sign-in grant.", true);
        }
        String presented = existing.get();
        return switch (client.refresh(origin, presented)) {
            case DeviceAuthClient.RefreshResult.Renewed renewed -> {
                DeviceAuthClient.Account account = renewed.account();
                if (!accountId.equals(account.id())) {
                    throw new IOException("Renewed grant returned an unexpected account.");
                }
                if (account.refreshToken() == null || account.refreshToken().isBlank()) {
                    throw new IOException("Renewed grant response did not include a rotated refresh token.");
                }
                // Persist the rotated grant before returning the access token so a crash cannot lose it.
                store.save(origin, accountId, account.refreshToken());
                yield new RenewResult.Renewed(account);
            }
            case DeviceAuthClient.RefreshResult.SignedOut signedOut -> {
                boolean cleared = store.deleteIfMatches(origin, accountId, presented);
                yield new RenewResult.SignedOut(signedOut.error(), cleared);
            }
            case DeviceAuthClient.RefreshResult.RetryLater retryLater ->
                    new RenewResult.RetryLater(retryLater.retryAfterSeconds());
        };
    }

    public boolean signOut(String origin, UUID accountId) throws InterruptedException {
        return signOut(origin, accountId, () -> { });
    }

    boolean signOut(String origin, UUID accountId, Runnable afterLocalCleanup) throws InterruptedException {
        Optional<String> existing = store.load(origin, accountId);
        // Delete the local copy unconditionally so offline sign-out clears local credentials.
        store.delete(origin, accountId);
        afterLocalCleanup.run();
        if (existing.isEmpty()) {
            return true;
        }
        try {
            client.signOut(origin, existing.get());
            return true;
        } catch (IOException transportFailure) {
            return false;
        }
    }
}
