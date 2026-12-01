package com.daymark.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@ConditionalOnProperty(name = "daymark.auth.enabled", havingValue = "true")
final class DeviceGrantController {
    static final String TOKEN = "/api/v1/auth/token";
    static final String SIGN_OUT = "/api/v1/auth/sign-out";
    private static final String SCHEME = "DeviceGrant";

    private final DeviceGrantService grants;
    private final ServerConfiguration.IngressSettings ingress;

    DeviceGrantController(DeviceGrantService grants, ServerConfiguration.IngressSettings ingress) {
        this.grants = grants;
        this.ingress = ingress;
    }

    @PostMapping(TOKEN)
    ResponseEntity<DeviceLoginService.SignedIn> refresh(HttpServletRequest request) throws IOException {
        AuthHttpRequests.requireEmpty(request);
        var result = grants.refresh(
                ClientSource.resolve(request, ingress.trustedHops()),
                AuthHttpRequests.authorizationToken(request, SCHEME));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(SIGN_OUT)
    ResponseEntity<Void> signOut(HttpServletRequest request) throws IOException {
        AuthHttpRequests.requireEmpty(request);
        grants.signOut(
                ClientSource.resolve(request, ingress.trustedHops()),
                AuthHttpRequests.authorizationToken(request, SCHEME));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @ExceptionHandler(DeviceGrantService.Failure.class)
    ResponseEntity<ApiError> failure(DeviceGrantService.Failure error) {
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

    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<ApiError> storageUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(new ApiError("storage_unavailable", "Task storage is temporarily unavailable."));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError> storageError() {
        return ResponseEntity.internalServerError().cacheControl(CacheControl.noStore())
                .body(new ApiError("storage_error", "The operation failed."));
    }
}
