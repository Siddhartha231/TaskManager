package com.daymark.sync;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

final class RetryAfter {
    private static final Duration DEFAULT_DELAY = Duration.ofSeconds(30);

    private RetryAfter() { }

    static Duration read(HttpHeaders headers, Instant now) {
        return headers.firstValue("Retry-After").map(value -> parse(value.trim(), now)).orElse(DEFAULT_DELAY);
    }

    private static Duration parse(String value, Instant now) {
        try {
            long seconds = Long.parseLong(value);
            return seconds >= 0 ? Duration.ofSeconds(seconds) : DEFAULT_DELAY;
        } catch (NumberFormatException notSeconds) {
            try {
                var deadline = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration delay = Duration.between(now, deadline);
                return delay.isNegative() ? Duration.ZERO : delay;
            } catch (DateTimeParseException invalidDate) {
                return DEFAULT_DELAY;
            }
        }
    }
}
