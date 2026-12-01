package com.daymark.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.io.IOException;

final class AuthHttpRequests {
    private AuthHttpRequests() {
    }

    static void requireEmpty(HttpServletRequest request) throws IOException {
        if (request.getHeader(HttpHeaders.ORIGIN) != null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "browser_origin_denied", "Start device sign-in in Daymark.");
        }
        if (request.getContentLengthLong() > 0 || request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                || request.getInputStream().read() != -1) {
            throw ApiException.badRequest("unexpected_body", "Device sign-in requests require an empty body.");
        }
    }

    static String authorizationToken(HttpServletRequest request, String scheme) {
        var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
        if (!headers.hasMoreElements()) {
            return null;
        }
        String value = headers.nextElement();
        String prefix = scheme + " ";
        if (headers.hasMoreElements() || !value.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        return value.substring(prefix.length());
    }
}
