package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GitHubDeviceClientTest {
    private static final String CLIENT_ID = "Iv1PublicClientId";
    private static final String DEVICE_CODE = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcd";
    private static final String TOKEN = "gho_exampleToken.123";
    private static final String SECRET_SENTINEL = "must-never-be-sent";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void constructsFixedDeviceAndTokenRequestsWithoutScopesOrSecret() {
        FakeTransport transport = new FakeTransport(
                response(200, "{\"device_code\":\"" + DEVICE_CODE + "\",\"user_code\":\"ABCD-1234\","
                        + "\"verification_uri\":\"https://github.com/login/device\",\"expires_in\":600,\"interval\":5}"),
                response(200, "{\"access_token\":\"" + TOKEN + "\",\"token_type\":\"bearer\",\"scope\":\"\"}"));
        GitHubDeviceClient client = client(transport);

        client.start();
        assertInstanceOf(GitHubDeviceClient.Approved.class, client.poll(DEVICE_CODE));

        HttpRequest start = transport.requests.get(0);
        assertEquals("https://github.com/login/device/code", start.uri().toString());
        assertEquals("POST", start.method());
        assertEquals("application/json", start.headers().firstValue("Accept").orElseThrow());
        assertEquals("application/x-www-form-urlencoded", start.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("client_id=" + CLIENT_ID, body(start));

        HttpRequest poll = transport.requests.get(1);
        assertEquals("https://github.com/login/oauth/access_token", poll.uri().toString());
        assertEquals("POST", poll.method());
        assertEquals("client_id=" + CLIENT_ID + "&device_code=" + DEVICE_CODE
                + "&grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code", body(poll));
        String requests = transport.requests.toString();
        assertTrue(!requests.contains("scope"));
        assertTrue(!requests.contains(SECRET_SENTINEL));
    }

    @Test
    void returnsPendingSlowDownExpiredAndDeniedOAuthOutcomes() {
        FakeTransport transport = new FakeTransport(
                response(200, "{\"error\":\"authorization_pending\"}"),
                response(200, "{\"error\":\"slow_down\",\"interval\":9}"),
                response(200, "{\"error\":\"expired_token\"}"),
                response(200, "{\"error\":\"token_expired\"}"),
                response(200, "{\"error\":\"access_denied\"}"));
        GitHubDeviceClient client = client(transport);

        assertEquals(new GitHubDeviceClient.Pending(0), client.poll(DEVICE_CODE));
        assertEquals(new GitHubDeviceClient.Pending(9), client.poll(DEVICE_CODE));
        assertEquals(GitHubDeviceClient.End.EXPIRED, client.poll(DEVICE_CODE));
        assertEquals(GitHubDeviceClient.End.EXPIRED, client.poll(DEVICE_CODE));
        assertEquals(GitHubDeviceClient.End.DENIED, client.poll(DEVICE_CODE));
    }

    @Test
    void rejectsMalformedJsonForgedVerificationUriAndInvalidTokenScopes() {
        assertRejected(response(200, "{not-json"), GitHubDeviceClient::start);
        assertRejected(response(200, "{\"device_code\":\"" + DEVICE_CODE + "\",\"user_code\":\"ABCD-1234\","
                + "\"verification_uri\":\"https://evil.example/login/device\",\"expires_in\":600,\"interval\":5}"),
                GitHubDeviceClient::start);
        assertRejected(response(200, "{\"access_token\":\"" + TOKEN + "\",\"token_type\":\"bearer\",\"scope\":\"repo\"}"),
                c -> c.poll(DEVICE_CODE));
        assertRejected(response(200, "{\"access_token\":\"" + TOKEN + "\",\"token_type\":\"bearer\"}"),
                c -> c.poll(DEVICE_CODE));
    }

    @Test
    void identifiesOnlyValidGitHubUserAndUsesFixedUserEndpoint() {
        FakeTransport transport = new FakeTransport(response(200, "{\"id\":42,\"login\":\"valid-login\"}"));
        GitHubDeviceClient client = client(transport);

        assertEquals(new GitHubDeviceClient.Identity(42, "valid-login"),
                client.identify(new GitHubDeviceClient.Approved(TOKEN)));
        HttpRequest request = transport.requests.get(0);
        assertEquals("https://api.github.com/user", request.uri().toString());
        assertEquals("GET", request.method());
        assertEquals("Bearer " + TOKEN, request.headers().firstValue("Authorization").orElseThrow());
        assertRejected(response(200, "{\"id\":0,\"login\":\"valid-login\"}"),
                c -> c.identify(new GitHubDeviceClient.Approved(TOKEN)));
        assertRejected(response(200, "{\"id\":42,\"login\":\"bad/login\"}"),
                c -> c.identify(new GitHubDeviceClient.Approved(TOKEN)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"incorrect_device_code", "provider-secret-error-value"})
    void classifiesUnrecognizedOAuthErrorsWithoutForwardingGitHubValues(String untrusted) {
        FakeTransport transport = new FakeTransport(response(400, "{\"error\":\"" + untrusted + "\"}"));
        var failure = assertThrows(GitHubDeviceClient.Rejected.class,
                () -> client(transport).poll(DEVICE_CODE));
        assertTrue(failure.unrecognizedOAuthError);
        assertTrue(!String.valueOf(failure.getMessage()).contains(untrusted));
        assertTrue(!String.valueOf(failure).contains(untrusted));
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    void httpThrottlingAndServerErrorsAreDefiniteAndKeepRetryAfter(int status) {
        var headers = Map.of("Retry-After", List.of("12"));
        var transport = new FakeTransport(new Reply(status, new byte[0], HttpHeaders.of(headers, (key, value) -> true)));
        var failure = assertThrows(GitHubDeviceClient.TemporaryFailure.class,
                () -> client(transport).poll(DEVICE_CODE));
        assertEquals(12, failure.retryAfter);
        assertFalse(failure.ambiguousRedemption);
    }

    @Test
    void aTokenPostTimeoutIsAmbiguous() {
        var response = new CompletableFuture<HttpResponse<byte[]>>() {
            @Override
            public HttpResponse<byte[]> get(long timeout, TimeUnit unit) throws TimeoutException {
                throw new TimeoutException();
            }
        };
        assertAmbiguousTokenRedemption(response);
    }

    @Test
    void aTokenPostIoFailureIsAmbiguous() {
        assertAmbiguousTokenRedemption(CompletableFuture.failedFuture(new IOException("synthetic transport failure")));
    }

    private static void assertAmbiguousTokenRedemption(CompletableFuture<HttpResponse<byte[]>> response) {
        var http = mock(HttpClient.class);
        when(http.<byte[]>sendAsync(any(), any())).thenReturn(response);
        var client = new GitHubDeviceClient(http, JSON, CLIENT_ID);
        var failure = assertThrows(GitHubDeviceClient.TemporaryFailure.class, () -> client.poll(DEVICE_CODE));
        assertEquals(0, failure.retryAfter);
        assertTrue(failure.ambiguousRedemption);
    }

    private static GitHubDeviceClient client(FakeTransport transport) {
        return new GitHubDeviceClient(transport.http, JSON, CLIENT_ID);
    }

    private static Reply response(int status, String body) {
        return new Reply(status, body.getBytes(StandardCharsets.UTF_8), HttpHeaders.of(Map.of(), (key, value) -> true));
    }

    private static void assertRejected(Reply response, ClientAction action) {
        assertThrows(GitHubDeviceClient.Rejected.class, () -> action.run(client(new FakeTransport(response))));
    }

    private static String body(HttpRequest request) {
        StringBuilder value = new StringBuilder();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) { value.append(StandardCharsets.UTF_8.decode(item)); }
            @Override public void onError(Throwable throwable) { throw new AssertionError(throwable); }
            @Override public void onComplete() { }
        });
        return value.toString();
    }

    @FunctionalInterface private interface ClientAction { Object run(GitHubDeviceClient client); }

    private record Reply(int status, byte[] body, HttpHeaders headers) { }

    private static final class FakeTransport {
        private final HttpClient http = mock(HttpClient.class);
        private final List<HttpRequest> requests = new ArrayList<>();
        private final List<Reply> responses;
        private int nextResponse;

        private FakeTransport(Reply... responses) {
            this.responses = List.of(responses);
            when(http.<byte[]>sendAsync(any(), any())).thenAnswer(invocation -> {
                HttpRequest request = invocation.getArgument(0);
                HttpResponse.BodyHandler<byte[]> handler = invocation.getArgument(1);
                requests.add(request);
                Reply canned = this.responses.get(nextResponse++);
                HttpResponse.ResponseInfo info = mock(HttpResponse.ResponseInfo.class);
                when(info.statusCode()).thenReturn(canned.status());
                HttpResponse.BodySubscriber<byte[]> subscriber = handler.apply(info);
                subscriber.onSubscribe(new Flow.Subscription() {
                    @Override public void request(long n) { }
                    @Override public void cancel() { }
                });
                subscriber.onNext(List.of(ByteBuffer.wrap(canned.body())));
                subscriber.onComplete();
                return subscriber.getBody().thenApply(bytes -> mockResponse(canned, bytes)).toCompletableFuture();
            });
        }

        private static HttpResponse<byte[]> mockResponse(Reply reply, byte[] body) {
            @SuppressWarnings("unchecked")
            HttpResponse<byte[]> result = mock(HttpResponse.class);
            when(result.statusCode()).thenReturn(reply.status());
            when(result.headers()).thenReturn(reply.headers());
            when(result.body()).thenReturn(body);
            return result;
        }
    }
}
