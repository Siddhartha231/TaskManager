package com.daymark.server;

import com.daymark.http.BoundedBody;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

final class GitHubDeviceClient {
    static final String VERIFICATION_URI = "https://github.com/login/device";
    private static final URI START = URI.create(VERIFICATION_URI + "/code");
    private static final URI TOKEN = URI.create("https://github.com/login/oauth/access_token");
    private static final URI USER = URI.create("https://api.github.com/user");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_RESPONSE_BYTES = 16_384;
    private static final Pattern DEVICE_CODE = Pattern.compile("[A-Za-z0-9]{40}");
    private static final Pattern USER_CODE = Pattern.compile("[A-Z0-9]{4}-[A-Z0-9]{4}");
    private static final Pattern ACCESS_TOKEN = Pattern.compile("[A-Za-z0-9._~-]{1,1024}");
    private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final HttpClient http;
    private final ObjectReader json;
    private final String clientId;

    GitHubDeviceClient(HttpClient http, JsonMapper json, String clientId) {
        this.http = http;
        this.json = json.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.clientId = clientId;
    }

    DeviceCode start() {
        JsonNode body = exchange(post(START, "client_id=" + clientId), false);
        String deviceCode = text(body, "device_code", DEVICE_CODE);
        String userCode = text(body, "user_code", USER_CODE);
        if (!VERIFICATION_URI.equals(string(body, "verification_uri"))) {
            throw new Rejected();
        }
        return new DeviceCode(deviceCode, userCode, seconds(body, "expires_in"), seconds(body, "interval"));
    }

    Poll poll(String deviceCode) {
        JsonNode body = exchange(post(TOKEN, "client_id=" + clientId + "&device_code=" + deviceCode
                + "&grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code"), true);
        if (body.has("error")) {
            String error = string(body, "error");
            if (error == null || body.has("access_token")) {
                throw new Rejected();
            }
            return switch (error) {
                case "authorization_pending" -> new Pending(0);
                case "slow_down" -> new Pending(seconds(body, "interval"));
                case "expired_token", "token_expired" -> End.EXPIRED;
                case "access_denied" -> End.DENIED;
                default -> throw new Rejected(true);
            };
        }
        if (!"bearer".equalsIgnoreCase(string(body, "token_type")) || !"".equals(string(body, "scope"))) {
            throw new Rejected();
        }
        return new Approved(text(body, "access_token", ACCESS_TOKEN));
    }

    Identity identify(Approved approval) {
        JsonNode body = exchange(HttpRequest.newBuilder(USER).timeout(TIMEOUT)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2026-03-10")
                .header("Authorization", "Bearer " + approval.accessToken())
                .GET().build(), false);
        JsonNode id = body.path("id");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) {
            throw new Rejected();
        }
        return new Identity(id.longValue(), text(body, "login", LOGIN));
    }

    private JsonNode exchange(HttpRequest request, boolean tokenRedemption) {
        var response = http.sendAsync(request, BoundedBody.bytes(MAX_RESPONSE_BYTES));
        try {
            var result = response.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            int status = result.statusCode();
            if (status == 429 || status >= 500) {
                throw new TemporaryFailure(result.headers().firstValue("Retry-After")
                        .map(GitHubDeviceClient::retryAfter).orElse(0));
            }
            if (status != 200 && (!tokenRedemption || status < 400 || status >= 500)) {
                throw new Rejected();
            }
            JsonNode body = json.readTree(result.body());
            if (body == null || !body.isObject() || (status != 200 && !body.has("error"))) {
                throw new Rejected();
            }
            return body;
        } catch (TimeoutException | ExecutionException failure) {
            throw new TemporaryFailure(0, tokenRedemption);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TemporaryFailure(0, tokenRedemption);
        } catch (JacksonException invalidResponse) {
            throw new Rejected();
        } finally {
            response.cancel(true);
        }
    }

    private static HttpRequest post(URI uri, String body) {
        return HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Accept", "application/json")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String text(JsonNode body, String field, Pattern allowed) {
        String value = string(body, field);
        if (value == null || !allowed.matcher(value).matches()) {
            throw new Rejected();
        }
        return value;
    }

    private static String string(JsonNode body, String field) {
        JsonNode value = body.path(field);
        return value.isString() ? value.stringValue() : null;
    }

    private static int seconds(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > 86_400) {
            throw new Rejected();
        }
        return value.intValue();
    }

    private static int retryAfter(String value) {
        try {
            return Math.max(0, Math.min(86_400, Integer.parseInt(value)));
        } catch (NumberFormatException unsupported) {
            return 0;
        }
    }

    record DeviceCode(String deviceCode, String userCode, int expiresIn, int interval) {
        @Override public String toString() { return "GitHub device grant"; }
    }
    record Identity(long id, String login) { }
    sealed interface Poll permits Pending, Approved, End { }
    record Pending(int increasedInterval) implements Poll { }
    record Approved(String accessToken) implements Poll {
        @Override public String toString() { return "Approved GitHub device grant"; }
    }
    enum End implements Poll { EXPIRED, DENIED }
    static final class TemporaryFailure extends RuntimeException {
        final int retryAfter;
        final boolean ambiguousRedemption;

        TemporaryFailure(int retryAfter) { this(retryAfter, false); }

        TemporaryFailure(int retryAfter, boolean ambiguousRedemption) {
            this.retryAfter = retryAfter;
            this.ambiguousRedemption = ambiguousRedemption;
        }
    }

    static final class Rejected extends RuntimeException {
        final boolean unrecognizedOAuthError;

        Rejected() { this(false); }
        Rejected(boolean unrecognizedOAuthError) { this.unrecognizedOAuthError = unrecognizedOAuthError; }
    }
}
