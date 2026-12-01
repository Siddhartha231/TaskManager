package com.daymark.sync;

/** Account-scoped view of the outbound queue. */
public record SyncStatus(State state, int pending, int failed, int blocked) {
    public enum State { SIGNED_OUT, SYNCING, SYNCED, PENDING, OFFLINE, ATTENTION_NEEDED }

    public String label() {
        return switch (state) {
            case SIGNED_OUT -> "";
            case SYNCING -> "Syncing...";
            case SYNCED -> "Synced";
            case PENDING -> "Pending (" + pending + ")";
            case OFFLINE -> pending == 0 ? "Offline" : "Offline (" + pending + " pending)";
            case ATTENTION_NEEDED -> "Sync issue (" + (failed + blocked) + ")";
        };
    }
}
