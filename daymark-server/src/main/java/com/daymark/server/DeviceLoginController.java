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
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

@RestController
@ConditionalOnProperty(name = "daymark.auth.enabled", havingValue = "true")
final class DeviceLoginController {
    static final String SESSIONS = "/api/v1/auth/github/device/sessions";
    static final String SESSION = SESSIONS + "/{id}";
    static final String POLL = SESSION + "/poll";
    private static final String SCHEME = "DeviceSession";

    private final DeviceLoginService login;
    private final ServerConfiguration.IngressSettings ingress;

    DeviceLoginController(DeviceLoginService login, ServerConfiguration.IngressSettings ingress) {
        this.login = login;
        this.ingress = ingress;
    }

    @PostMapping(SESSIONS)
    ResponseEntity<DeviceLoginService.Started> start(HttpServletRequest request) throws IOException {
        requireEmpty(request);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(login.start(ClientSource.resolve(request, ingress.trustedHops())));
    }

    @PostMapping(POLL)
    ResponseEntity<DeviceLoginService.PollResponse> poll(HttpServletRequest request, @PathVariable("id") String id)
            throws IOException {
        requireEmpty(request);
        var result = login.poll(ClientSource.resolve(request, ingress.trustedHops()), id, secret(request));
        HttpStatus status = result instanceof DeviceLoginService.Pending ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }

    @DeleteMapping(SESSION)
    ResponseEntity<Void> cancel(HttpServletRequest request, @PathVariable("id") String id) throws IOException {
        requireEmpty(request);
        login.cancel(ClientSource.resolve(request, ingress.trustedHops()), id, secret(request));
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

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> requestError(ApiException error) {
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore()).body(error.error);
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

final class ClientSource {
    private static final String HEADER = "X-Forwarded-For";
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile("(?:" + OCTET + "\\.){3}" + OCTET);
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("[0-9a-fA-F:.]{2,45}");

    private ClientSource() {
    }

    static String resolve(HttpServletRequest request, int trustedHops) {
        if (trustedHops == 0) {
            return request.getRemoteAddr();
        }
        var headers = request.getHeaders(HEADER);
        String lastHeader = "";
        int lines = 0;
        while (headers.hasMoreElements()) {
            String next = headers.nextElement();
            lastHeader = next == null ? "" : next;
            lines++;
        }
        // The router appends to a single header line. With several lines, the line it extended is ambiguous,
        // so a client could choose its own quota key; reject instead of guessing.
        if (lines != 1) {
            throw invalidAddress();
        }
        String address = lastHeader.substring(lastHeader.lastIndexOf(',') + 1).trim();
        if (IPV4.matcher(address).matches()) {
            return address;
        }
        int lastColon = address.lastIndexOf(':');
        if (lastColon >= 0 && IPV6_CHARACTERS.matcher(address).matches()
                && (address.indexOf('.') < 0 || IPV4.matcher(address.substring(lastColon + 1)).matches())) {
            try {
                // Brackets force IPv6 literal parsing. Formatting the result gives each IP one quota key.
                return InetAddress.getByName("[" + address + "]").getHostAddress();
            } catch (UnknownHostException invalidLiteral) {
                throw invalidAddress();
            }
        }
        throw invalidAddress();
    }

    private static ApiException invalidAddress() {
        return ApiException.badRequest("invalid_client_address", "The trusted router must supply a valid client address.");
    }
}
