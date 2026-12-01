package com.daymark.auth;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Persistent per-origin, per-account storage for rotating device sign-in grants. */
public interface CredentialStore {
    String SERVICE_NAME = "Daymark";

    Optional<String> load(String origin, UUID accountId);

    void save(String origin, UUID accountId, String refreshToken);

    void delete(String origin, UUID accountId);

    /**
     * Deletes the stored credential only if it currently matches {@code expectedToken}.
     *
     * @return {@code true} if the matching credential was deleted or absent, {@code false} if a different token is stored.
     */
    default boolean deleteIfMatches(String origin, UUID accountId, String expectedToken) {
        Optional<String> current = load(origin, accountId);
        if (current.isEmpty()) {
            return true;
        }
        if (!current.get().equals(expectedToken)) {
            return false;
        }
        delete(origin, accountId);
        return true;
    }

    static String credentialKey(String origin, UUID accountId) {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(accountId, "accountId");
        URI uri = DeviceAuthClient.validateOrigin(origin);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        boolean defaultPort = port == -1
                || ("https".equals(scheme) && port == 443)
                || ("http".equals(scheme) && port == 80);
        String normalizedOrigin = defaultPort
                ? scheme + "://" + host
                : scheme + "://" + host + ":" + port;
        return normalizedOrigin + "|" + accountId;
    }
}
