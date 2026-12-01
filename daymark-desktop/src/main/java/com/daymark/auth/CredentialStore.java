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
