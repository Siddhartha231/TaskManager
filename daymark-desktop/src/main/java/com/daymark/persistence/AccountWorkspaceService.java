package com.daymark.persistence;

import com.daymark.auth.DeviceAuthClient;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;

import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

public final class AccountWorkspaceService {
    private final DatabaseManager db;
    private final Connection connection;

    public AccountWorkspaceService(DatabaseManager db) {
        this.db = db;
        this.connection = db.getConnection();
    }

    public long openAccount(String origin, UUID accountUuid, String githubLogin) {
        String normalizedOrigin = normalizeOrigin(origin);
        return db.write(() -> {
            String sql = """
                    INSERT INTO sync_accounts(api_origin, account_uuid, github_login) VALUES (?, ?, ?)
                    ON CONFLICT(api_origin, account_uuid) DO UPDATE SET github_login = excluded.github_login
                    RETURNING id
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, normalizedOrigin);
                ps.setString(2, accountUuid.toString());
                ps.setString(3, githubLogin);
                try (ResultSet result = ps.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Account association returned no ID");
                    }
                    return result.getLong(1);
                }
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
    }

    public static String normalizeOrigin(String origin) {
        URI uri = DeviceAuthClient.validateOrigin(origin);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if ((scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80)) {
            port = -1;
        }
        try {
            return new URI(scheme, null, uri.getHost().toLowerCase(Locale.ROOT), port, null, null, null)
                    .toASCIIString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid Daymark API origin", e);
        }
    }
}
