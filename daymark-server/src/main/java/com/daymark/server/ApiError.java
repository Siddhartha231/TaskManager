package com.daymark.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.HttpStatus;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
record ApiError(String code, String message, List<FieldError> errors) {
    static final ApiError UNAUTHORIZED = new ApiError("unauthorized", "Authentication required.");

    ApiError(String code, String message) {
        this(code, message, null);
    }

    record FieldError(String field, String code, String message) { }
}

final class ApiException extends RuntimeException {
    final HttpStatus status;
    final ApiError error;

    ApiException(HttpStatus status, ApiError error) {
        super(error.message());
        this.status = status;
        this.error = error;
    }

    ApiException(HttpStatus status, String code, String message) {
        this(status, new ApiError(code, message));
    }

    static ApiException badRequest(String code, String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, message);
    }

    static ApiException payloadTooLarge() {
        return new ApiException(HttpStatus.CONTENT_TOO_LARGE, "payload_too_large",
                "Request body exceeds the 2 MiB limit.");
    }

    static ApiException validation(List<ApiError.FieldError> errors) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT,
                new ApiError("validation_failed", "One or more task fields are invalid.", List.copyOf(errors)));
    }

    static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "task_not_found", "Task not found.");
    }

    static ApiException taskConflict(boolean deleted) {
        return deleted
                ? new ApiException(HttpStatus.CONFLICT, "task_deleted", "This task has been deleted.")
                : new ApiException(HttpStatus.CONFLICT, "task_exists", "This task already exists.");
    }
}
