package com.daymark.sync;

/** Account-scoped status for outbound delivery and the inbound change feed. */
public record SyncStatus(State state, int pending, int failed, int blocked, String pullError) {
    public enum State { SIGNED_OUT, SYNCING, SYNCED, PENDING, OFFLINE, ATTENTION_NEEDED }

    public SyncStatus(State state, int pending, int failed, int blocked) {
        this(state, pending, failed, blocked, null);
    }

    public boolean hasIssues() {
        return pullError != null || failed > 0 || blocked > 0;
    }

    public String pullIssueDescription() {
        if (pullError == null) return "";
        if ("invalid_cursor".equals(pullError)) {
            return "Receiving changes is paused because the server rejected the saved sync cursor.";
        }
        return "Receiving changes is paused (" + pullError + ").";
    }

    public String label() {
        return switch (state) {
            case SIGNED_OUT -> "";
            case SYNCING -> "Syncing...";
            case SYNCED -> "Synced";
            case PENDING -> "Pending (" + pending + ")";
            case OFFLINE -> pending == 0 ? "Offline" : "Offline (" + pending + " pending)";
            case ATTENTION_NEEDED -> "Sync issue (" + (failed + blocked + (pullError == null ? 0 : 1)) + ")";
        };
    }
}
