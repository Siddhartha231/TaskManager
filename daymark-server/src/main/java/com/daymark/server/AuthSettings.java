package com.daymark.server;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@ConfigurationProperties("daymark.auth")
record AuthSettings(boolean enabled, @DefaultValue("local") Environment environment, String githubClientId,
                    URI issuer, String activeKeyId, String privateKey, Map<String, String> publicKeys,
                    Set<Long> allowedGithubIds) {
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9]{1,128}");

    AuthSettings {
        publicKeys = publicKeys == null ? Map.of() : Map.copyOf(publicKeys);
        allowedGithubIds = allowedGithubIds == null ? Set.of() : Set.copyOf(allowedGithubIds);
        if (environment == Environment.DEPLOYED && (!enabled || allowedGithubIds.isEmpty())) {
            throw new IllegalArgumentException("Deployed Daymark requires enabled authentication and a GitHub ID allowlist.");
        }
        if (allowedGithubIds.stream().anyMatch(id -> id <= 0)) {
            throw new IllegalArgumentException("Allowed GitHub IDs must be positive.");
        }
        if (enabled && (githubClientId == null || !CLIENT_ID.matcher(githubClientId).matches())) {
            throw new IllegalArgumentException("Configure a valid Daymark GitHub OAuth client ID.");
        }
        if (enabled && !validIssuer(issuer, environment)) {
            throw new IllegalArgumentException("Configure a Daymark issuer origin using HTTPS or local loopback HTTP.");
        }
    }

    private static boolean validIssuer(URI issuer, Environment environment) {
        return issuer != null && issuer.getHost() != null && issuer.getRawUserInfo() == null
                && issuer.getRawQuery() == null && issuer.getRawFragment() == null && issuer.getRawPath().isEmpty()
                && issuer.getPort() != 0 && issuer.getPort() <= 65535
                && ("https".equals(issuer.getScheme()) || (environment == Environment.LOCAL
                && "http".equals(issuer.getScheme()) && loopback(issuer.getHost())));
    }

    static boolean loopback(String host) {
        return "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
    }

    boolean permits(long githubId) {
        return allowedGithubIds.isEmpty() || allowedGithubIds.contains(githubId);
    }

    @Override
    public String toString() {
        return "Daymark authentication settings (" + environment + ")";
    }

    enum Environment { LOCAL, DEPLOYED }
}
