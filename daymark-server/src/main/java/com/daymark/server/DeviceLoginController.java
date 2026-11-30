package com.daymark.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@ConditionalOnProperty(name = "daymark.auth.enabled", havingValue = "true")
final class DeviceLoginController {
    static final String SESSIONS = "/api/v1/auth/github/device/sessions";
    static final String SESSION = SESSIONS + "/{id}";
    static final String POLL = SESSION + "/poll";
    private static final String SCHEME = "DeviceSession";

    private final DeviceLoginService login;

    DeviceLoginController(DeviceLoginService login) {
        this.login = login;
    }

    @PostMapping(SESSIONS)
    ResponseEntity<DeviceLoginService.Started> start(HttpServletRequest request) throws IOException {
        requireEmpty(request);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(login.start(request.getRemoteAddr()));
    }

    @PostMapping(POLL)
    ResponseEntity<DeviceLoginService.PollResponse> poll(HttpServletRequest request, @PathVariable("id") String id)
            throws IOException {
        requireEmpty(request);
        var result = login.poll(request.getRemoteAddr(), id, secret(request));
        HttpStatus status = result instanceof DeviceLoginService.Pending ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }

    @DeleteMapping(SESSION)
    ResponseEntity<Void> cancel(HttpServletRequest request, @PathVariable("id") String id) throws IOException {
        requireEmpty(request);
        login.cancel(request.getRemoteAddr(), id, secret(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(DeviceLoginService.Failure.class)
    ResponseEntity<ApiError> failure(DeviceLoginService.Failure error) {
        var response = ResponseEntity.status(error.status).cacheControl(CacheControl.noStore());
        if (error.retryAfter != null) {
            response.header(HttpHeaders.RETRY_AFTER, error.retryAfter.toString());
        }
        if (error.status == HttpStatus.UNAUTHORIZED) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, SCHEME);
        }
        return response.body(error.error);
    }

    private static void requireEmpty(HttpServletRequest request) throws IOException {
        if (request.getHeader(HttpHeaders.ORIGIN) != null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "browser_origin_denied", "Start device sign-in in Daymark.");
        }
        if (request.getContentLengthLong() > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                || request.getInputStream().read() != -1) {
            throw ApiException.badRequest("unexpected_body", "Device sign-in requests require an empty body.");
        }
    }

    private static String secret(HttpServletRequest request) {
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (!headers.hasMoreElements()) {
            return null;
        }
        String value = headers.nextElement();
        String prefix = SCHEME + " ";
        if (headers.hasMoreElements() || !value.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        return value.substring(prefix.length());
    }
}
