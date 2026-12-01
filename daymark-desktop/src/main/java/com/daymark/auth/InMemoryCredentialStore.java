package com.daymark.auth;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Thread-safe in-memory CredentialStore for tests. */
public final class InMemoryCredentialStore implements CredentialStore {
    private final ConcurrentHashMap<String, String> entries = new ConcurrentHashMap<>();

    @Override
    public Optional<String> load(String origin, UUID accountId) {
        return Optional.ofNullable(entries.get(CredentialStore.credentialKey(origin, accountId)));
    }

    @Override
    public void save(String origin, UUID accountId, String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalArgumentException("Refresh token must not be blank.");
        }
        entries.put(CredentialStore.credentialKey(origin, accountId), refreshToken);
    }

    @Override
    public void delete(String origin, UUID accountId) {
        entries.remove(CredentialStore.credentialKey(origin, accountId));
    }

    @Override
    public boolean deleteIfMatches(String origin, UUID accountId, String expectedToken) {
        String key = CredentialStore.credentialKey(origin, accountId);
        if (expectedToken == null) {
            return !entries.containsKey(key);
        }
        if (entries.remove(key, expectedToken)) {
            return true;
        }
        return !entries.containsKey(key);
    }
}
