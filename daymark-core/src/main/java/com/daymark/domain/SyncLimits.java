package com.daymark.domain;

/**
 * Shared synchronization wire bounds used by both the desktop client and the server.
 */
public final class SyncLimits {
    /** Maximum size in bytes accepted for error responses and empty-body DELETE receipts. */
    public static final int ERROR_RESPONSE_LIMIT_BYTES = 65_536;

    /** Minimum receipt response limit in bytes (matches the 64 KiB error response cap). */
    public static final int MIN_RECEIPT_BYTES = ERROR_RESPONSE_LIMIT_BYTES;

    /**
     * Fixed byte allowance for server-added receipt fields ({@code id}, {@code version},
     * {@code created_at}, {@code updated_at}, {@code deleted_at}, normalized defaults, and JSON
     * wrapper syntax).
     */
    public static final int RECEIPT_METADATA_ALLOWANCE_BYTES = 4_096;

    /**
     * Worst-case UTF-8 byte expansion when the server serializes JSON with non-ASCII escaping:
     * a 1-byte control character can become a 6-byte {@code \u005Cu00XX} escape, 2- and 3-byte
     * BMP characters become a 6-byte {@code \u005CuXXXX} escape (3x/2x), and 4-byte supplementary
     * characters become two 6-byte surrogate escapes (12 bytes total, 3x).
     */
    public static final int MAX_ESCAPE_EXPANSION = 6;

    /**
     * Maximum task write request size in bytes (2 MiB), enforced by the server's 413 check on
     * task writes and by the desktop client before enqueue, and used to bound the client's receipt
     * buffer against a hostile server.
     */
    public static final int MAX_REQUEST_BYTES = 2 * 1024 * 1024;

    /**
     * Absolute ceiling in bytes on any receipt response ({@code 6 * MAX_REQUEST_BYTES + 4 KiB}),
     * preventing memory exhaustion when a server sends an oversized payload.
     */
    public static final int MAX_RECEIPT_BYTES =
            MAX_REQUEST_BYTES * MAX_ESCAPE_EXPANSION + RECEIPT_METADATA_ALLOWANCE_BYTES;

    private SyncLimits() { }

    /**
     * Returns the maximum valid receipt response size in bytes for a task write request of
     * {@code requestBodyBytes} UTF-8 bytes.
     *
     * <p>Covers the server's worst-case {@code \u005CuXXXX} expansion
     * ({@value #MAX_ESCAPE_EXPANSION} bytes per request byte) plus
     * {@value #RECEIPT_METADATA_ALLOWANCE_BYTES} bytes for server-added fields, floored at
     * {@value #MIN_RECEIPT_BYTES} bytes and capped at {@value #MAX_RECEIPT_BYTES} bytes.
     */
    public static int maxReceiptBytes(int requestBodyBytes) {
        if (requestBodyBytes < 0) {
            throw new IllegalArgumentException("requestBodyBytes must not be negative: " + requestBodyBytes);
        }
        long worstCase = (long) requestBodyBytes * MAX_ESCAPE_EXPANSION + RECEIPT_METADATA_ALLOWANCE_BYTES;
        return (int) Math.min(MAX_RECEIPT_BYTES, Math.max(MIN_RECEIPT_BYTES, worstCase));
    }
}
