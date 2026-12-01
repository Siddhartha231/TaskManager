package com.daymark.server;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** Shares the per-source 60-request-per-minute auth window and device sign-in start quotas. */
final class AuthRateLimiter {
    static final int STARTS_PER_SOURCE = 3;
    static final int STARTS_GLOBAL = 20;
    static final int REQUESTS_PER_SOURCE = 60;
    private static final int MAX_SOURCES = 256;

    private final Map<String, Rate> rates = new HashMap<>();
    private Instant rateReset = Instant.MIN;
    private int globalStarts;

    synchronized int tryCountRequest(String source, Instant now) {
        Rate rate = rateFor(source, now);
        if (rate == null || rate.requests >= REQUESTS_PER_SOURCE) {
            return secondsUntil(now, rateReset);
        }
        rate.requests++;
        return -1;
    }

    synchronized int checkStartQuota(String source, Instant now) {
        Rate rate = rateFor(source, now);
        if (rate == null || rate.starts >= STARTS_PER_SOURCE || globalStarts >= STARTS_GLOBAL) {
            return secondsUntil(now, rateReset);
        }
        return -1;
    }

    synchronized void recordStart(String source, Instant now) {
        Rate rate = rateFor(source, now);
        if (rate != null) {
            rate.starts++;
            globalStarts++;
        }
    }

    static int secondsUntil(Instant now, Instant at) {
        Duration delay = Duration.between(now, at);
        return (int) Math.max(0, delay.getSeconds() + (delay.getNano() == 0 ? 0 : 1));
    }

    private Rate rateFor(String source, Instant now) {
        if (!now.isBefore(rateReset)) {
            rates.clear();
            globalStarts = 0;
            rateReset = now.plusSeconds(60);
        }
        Rate rate = rates.get(source);
        if (rate == null) {
            if (rates.size() >= MAX_SOURCES) {
                return null;
            }
            rate = new Rate();
            rates.put(source, rate);
        }
        return rate;
    }

    private static final class Rate {
        private int starts;
        private int requests;
    }
}
