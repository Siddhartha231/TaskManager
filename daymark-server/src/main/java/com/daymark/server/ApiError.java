package com.daymark.server;

record ApiError(String code, String message) {
    static final ApiError UNAUTHORIZED = new ApiError("unauthorized", "Authentication required.");
}
