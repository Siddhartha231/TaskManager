package com.daymark.auth;

import com.daymark.http.BoundedBody;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Client for the device session and rotating grant endpoints. */
public final class DeviceAuthClient implements AutoCloseable {
    public static final int DEFAULT_POLL_RETRY_SECONDS = 5;
    public static final int DEFAULT_REFRESH_RETRY_SECONDS = 30;
    public static final String VERIFICATION_URI = "https://github.com/login/device";
    private static final String PATH = "/api/v1/auth/github/device/sessions";
    private static final String TOKEN_PATH = "/api/v1/auth/token";
    private static final String SIGN_OUT_PATH = "/api/v1/auth/sign-out";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int MAX_RESPONSE_BYTES = 16_384;
    private final URI origin;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectReader json = JsonMapper.builder().build().reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public DeviceAuthClient() {
        this.origin = null;
    }

    public DeviceAuthClient(String configuredOrigin) {
        origin = validateOrigin(configuredOrigin);
    }

    public static URI validateOrigin(String value) {
        URI uri = URI.create(value);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) || uri.getPort() == 0 || uri.getPort() > 65535
                || !("https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme)
                    && ("127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host))))) {
            throw new IllegalArgumentException("API origin must be an HTTPS origin or literal HTTP loopback origin.");
        }
        return uri;
    }

    public record Session(UUID id, String secret, String code, Instant expiresAt, int pollSeconds) {
        @Override public String toString() { return "Device sign-in session"; }
    }

    public record Account(String token, Instant expiresAt, UUID id, String login, String refreshToken) {
        public Account(String token, Instant expiresAt, UUID id, String login) {
            this(token, expiresAt, id, login, null);
        }

        @Override public String toString() { return "Signed-in Daymark account"; }
    }

    public record PollResult(Account account, int retrySeconds, String error) { }

    public sealed interface RefreshResult
            permits RefreshResult.Renewed, RefreshResult.SignedOut, RefreshResult.RetryLater {
        record Renewed(Account account) implements RefreshResult { }
        record SignedOut(String error) implements RefreshResult { }
        record RetryLater(int retryAfterSeconds) implements RefreshResult { }
    }

    public Session start() throws IOException, InterruptedException {
        var response = send(request(requireOrigin(), PATH).POST(HttpRequest.BodyPublishers.noBody()).build(),
                BoundedBody.bytes(MAX_RESPONSE_BYTES));
        if (response.statusCode() != 201) throw new IOException("Could not start sign-in (HTTP " + response.statusCode() + ").");
        try {
            JsonNode body = json.readTree(response.body());
            if (!VERIFICATION_URI.equals(required(body, "verification_uri"))) throw new IllegalArgumentException();
            Session session = new Session(UUID.fromString(required(body, "session_id")), required(body, "session_secret"),
                    required(body, "user_code"), Instant.parse(required(body, "expires_at")), positive(body, "poll_after_seconds"));
            if (!session.expiresAt().isAfter(Instant.now())) throw new IllegalArgumentException();
            return session;
        } catch (RuntimeException invalidResponse) {
            throw new IOException("Invalid sign-in response.");
        }
    }

    public PollResult poll(Session session) throws IOException, InterruptedException {
        var response = send(request(requireOrigin(), PATH + "/" + session.id() + "/poll")
                .header("Authorization", "DeviceSession " + session.secret()).POST(HttpRequest.BodyPublishers.noBody()).build(),
                BoundedBody.bytes(MAX_RESPONSE_BYTES));
        int status = response.statusCode();
        if (status == 429 || status == 503) {
            int retry = response.headers().firstValue("Retry-After")
                    .map(value -> retryDelay(value, DEFAULT_POLL_RETRY_SECONDS))
                    .orElse(DEFAULT_POLL_RETRY_SECONDS);
            return new PollResult(null, retry, null);
        }
        if (status != 200 && status != 202) {
            return new PollResult(null, 0, switch (status) {
                case 401 -> "Sign-in session is no longer valid. Please try again.";
                case 403 -> "This GitHub account is not allowed to sign in.";
                case 410 -> endedMessage(response.body());
                case 502 -> restartMessage(response.body());
                default -> "Sign-in failed (HTTP " + status + "). Please try again.";
            });
        }
        try {
            JsonNode body = json.readTree(response.body());
            if (status == 202) {
                if (!"pending".equals(required(body, "status"))) throw new IllegalArgumentException();
                return new PollResult(null, positive(body, "poll_after_seconds"), null);
            }
            return new PollResult(parseAccount(body, false), 0, null);
        } catch (RuntimeException invalidResponse) {
            throw new IOException("Invalid sign-in response.");
        }
    }

    public RefreshResult refresh(String targetOrigin, String refreshToken) throws IOException, InterruptedException {
        URI validated = validateOrigin(targetOrigin);
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalArgumentException("Refresh token must not be blank.");
        }
        var response = send(request(validated, TOKEN_PATH)
                        .header("Authorization", "DeviceGrant " + refreshToken)
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                BoundedBody.bytes(MAX_RESPONSE_BYTES));
        int status = response.statusCode();
        if (status == 401) {
            return new RefreshResult.SignedOut("Your Daymark sign-in is no longer valid. Please sign in again.");
        }
        if (status == 403) {
            return new RefreshResult.SignedOut(forbiddenMessage(response.body()));
        }
        if (status == 429 || status == 503) {
            int retryAfter = response.headers().firstValue("Retry-After")
                    .map(value -> retryDelay(value, DEFAULT_REFRESH_RETRY_SECONDS))
                    .orElse(DEFAULT_REFRESH_RETRY_SECONDS);
            return new RefreshResult.RetryLater(retryAfter);
        }
        if (status != 200) {
            throw new IOException("Could not renew Daymark sign-in (HTTP " + status + ").");
        }
        try {
            return new RefreshResult.Renewed(parseAccount(json.readTree(response.body()), true));
        } catch (RuntimeException invalidResponse) {
            throw new IOException("Invalid sign-in response.");
        }
    }

    public void signOut(String targetOrigin, String refreshToken) throws IOException, InterruptedException {
        URI validated = validateOrigin(targetOrigin);
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalArgumentException("Refresh token must not be blank.");
        }
        var response = send(request(validated, SIGN_OUT_PATH)
                        .header("Authorization", "DeviceGrant " + refreshToken)
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 204) {
            throw new IOException("Could not sign out (HTTP " + response.statusCode() + ").");
        }
    }

    private Account parseAccount(JsonNode body, boolean requireRefreshToken) {
        if (!"Bearer".equalsIgnoreCase(required(body, "token_type"))) throw new IllegalArgumentException();
        int expires = positive(body, "expires_in");
        String refreshToken = requireRefreshToken ? required(body, "refresh_token") : optionalText(body, "refresh_token");
        JsonNode account = body.path("account");
        return new Account(required(body, "access_token"), Instant.now().plusSeconds(expires),
                UUID.fromString(required(account, "id")), required(account, "github_login"), refreshToken);
    }

    private String forbiddenMessage(byte[] response) {
        try {
            String code = required(json.readTree(response), "code");
            if ("account_not_allowed".equals(code)) {
                return "This GitHub account is not allowed to sign in.";
            }
            return "Sign-in is not permitted from this client.";
        } catch (RuntimeException invalidResponse) {
            return "Sign-in is not permitted from this client.";
        }
    }

    private String restartMessage(byte[] response) {
        try {
            JsonNode body = json.readTree(response);
            // Show fixed text only, never text from the response, which could come from a proxy.
            if ("sign_in_interrupted".equals(required(body, "code"))) {
                return "GitHub may have completed sign-in, but the response was lost. Start sign-in again.";
            }
            return "GitHub sign-in must be restarted. Please try again.";
        } catch (RuntimeException invalidResponse) {
            return "GitHub sign-in must be restarted. Please try again.";
        }
    }

    @Override public void close() { http.close(); }

    private String endedMessage(byte[] response) {
        String code;
        try {
            code = required(json.readTree(response), "code");
        } catch (RuntimeException invalidResponse) {
            return "This sign-in attempt ended. Please try again.";
        }
        return switch (code) {
            case "login_denied" -> "GitHub authorization was denied. Please try again.";
            case "login_cancelled" -> "Sign-in was cancelled. Please try again.";
            case "login_expired" -> "Sign-in expired. Please try again.";
            default -> "This sign-in attempt ended. Please try again.";
        };
    }

    public void cancel(Session session) throws IOException, InterruptedException {
        send(request(requireOrigin(), PATH + "/" + session.id())
                        .header("Authorization", "DeviceSession " + session.secret()).DELETE().build(),
                HttpResponse.BodyHandlers.discarding());
    }

    private URI requireOrigin() {
        if (origin == null) {
            throw new IllegalStateException("API origin is not configured.");
        }
        return origin;
    }

    private static HttpRequest.Builder request(URI targetOrigin, String path) {
        return HttpRequest.newBuilder(targetOrigin.resolve(path)).timeout(TIMEOUT).header("Accept", "application/json");
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> body)
            throws IOException, InterruptedException {
        var response = http.sendAsync(request, body);
        try {
            return response.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("Could not read the Daymark sign-in response.");
        } finally {
            response.cancel(true);
        }
    }

    private static String required(JsonNode body, String name) {
        JsonNode node = body.path(name);
        if (!node.isString() || node.stringValue().isBlank()) throw new IllegalArgumentException();
        return node.stringValue();
    }

    private static String optionalText(JsonNode body, String name) {
        if (!body.has(name)) {
            return null;
        }
        return required(body, name);
    }

    private static int positive(JsonNode body, String name) {
        JsonNode node = body.path(name);
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < 1) throw new IllegalArgumentException();
        return node.intValue();
    }

    private static int retryDelay(String value, int fallback) {
        try {
            return Math.max(1, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
