package com.daymark.server;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiExceptionHandler {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> apiError(ApiException ex) {
        var response = ResponseEntity.status(ex.status).contentType(MediaType.APPLICATION_JSON);
        if (ex.status == HttpStatus.UNAUTHORIZED) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        return response.body(ex.error);
    }

    @ExceptionHandler(TaskQueryService.InvalidLimitException.class)
    ResponseEntity<ApiError> invalidLimit() {
        return ResponseEntity.badRequest().body(new ApiError("invalid_limit", "Limit must be an integer from 1 to 200."));
    }

    @ExceptionHandler(PageTokens.InvalidPageException.class)
    ResponseEntity<ApiError> invalidPage() {
        return ResponseEntity.badRequest().body(new ApiError("invalid_page", "Page token is invalid."));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> unreadableBody() {
        return ResponseEntity.badRequest().body(new ApiError("malformed_json", "The request body is not valid JSON."));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiError> unsupportedMediaType() {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(new ApiError("unsupported_media_type", "Use Content-Type: application/json."));
    }

    @ExceptionHandler({TransientDataAccessException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<ApiError> unavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ApiError("storage_unavailable", "Task storage is temporarily unavailable."));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiError> storageError() {
        return ResponseEntity.internalServerError().body(new ApiError("storage_error", "The operation failed."));
    }
}
