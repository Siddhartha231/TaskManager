package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.persistence.SQLiteOutboxStore.Counts;
import com.daymark.sync.OutboxDeliveryClient.DeliveryResult;
import com.daymark.sync.OutboxDeliveryClient.Request;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.daymark.sync.SyncStatus.State.*;

/** Serializes outbound delivery. Session switches cancel the request and fence its result. */
public final class OutboundSyncEngine implements AutoCloseable {
    public record Binding(long sessionVersion, long syncAccountId, String apiOrigin, UUID accountUuid) {}

    /** Callbacks run on the worker. A UI listener must dispatch and recheck its binding. */
    public interface Listener {
        void status(Binding binding, SyncStatus status);
        void reload(Binding binding);
        void renew(Binding binding, String rejectedToken);
    }

    private final SQLiteOutboxStore store;
    private final OutboxDeliveryClient client;
    private final Listener listener;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "daymark-sync-push");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Object fence = new Object();
    private volatile boolean closed;

    // These fields are guarded by fence. The lock is never held while waiting on HTTP.
    private Session active;
    private CompletableFuture<DeliveryResult> inFlight;
    private ScheduledFuture<?> retry;
    private boolean retryAfterServer;
    private String rejectedToken;
    private boolean renewalRequested;
    private int failures;

    private record Session(Binding binding, Account access) {
        @Override
        public String toString() {
            return binding.toString();
        }
    }

    public OutboundSyncEngine(SQLiteOutboxStore store, OutboxDeliveryClient client, Listener listener) {
        this.store = Objects.requireNonNull(store);
        this.client = Objects.requireNonNull(client);
        this.listener = Objects.requireNonNull(listener);
    }

    public void activate(Binding binding, Account access) {
        Objects.requireNonNull(binding);
        if (access != null && !binding.accountUuid().equals(access.id())) {
            throw new IllegalArgumentException("Sync access belongs to a different account.");
        }
        synchronized (fence) {
            if (closed) return;
            if (active == null || !binding.equals(active.binding())) {
                reset();
            } else if (!Objects.equals(access, active.access())) {
                cancelRequest();
                if (access != null && !Objects.equals(access.token(), rejectedToken)) {
                    rejectedToken = null;
                    renewalRequested = false;
                }
            } else {
                return;
            }
            active = new Session(binding, access);
        }
        trigger();
    }

    public void deactivate() {
        synchronized (fence) {
            reset();
            active = null;
        }
    }

    /** Safe to call from a database after-commit hook. */
    public void trigger() {
        if (!closed && queued.compareAndSet(false, true)) {
            try {
                worker.execute(() -> {
                    queued.set(false);
                    drainOne();
                });
            } catch (RejectedExecutionException shutdown) {
                queued.set(false);
            }
        }
    }

    public void triggerManualSync() {
        synchronized (fence) {
            if (closed || active == null) return;
            if (!retryAfterServer) clearBackoff();
        }
        trigger();
    }

    private void drainOne() {
        Session session;
        synchronized (fence) {
            session = active;
        }
        if (session == null) return;

        Counts counts = new Counts(0, 0, 0);
        try {
            long accountId = session.binding().syncAccountId();
            counts = store.counts(accountId);
            Request request = store.peek(accountId);
            CompletableFuture<DeliveryResult> response;
            synchronized (fence) {
                if (active != session) return;
                if (retry != null) {
                    publish(session, settled(counts, OFFLINE), counts);
                    return;
                }
                Account access = session.access();
                if (!hasUsableAccess(access)) {
                    publish(session, settled(counts, counts.pending() == 0 ? OFFLINE : PENDING), counts);
                    requestRenewal(session, access == null ? null : access.token());
                    return;
                }
                if (request == null) {
                    publish(session, settled(counts, SYNCED), counts);
                    return;
                }
                publish(session, SYNCING, counts);
                inFlight = response = client.send(session.binding().apiOrigin(), access.token(), request);
            }

            DeliveryResult result;
            try {
                result = response.get();
            } catch (CancellationException cancelled) {
                return;
            } catch (ExecutionException failure) {
                result = new OutboxDeliveryClient.TransportFailure();
            } catch (InterruptedException interrupted) {
                response.cancel(true);
                Thread.currentThread().interrupt();
                return;
            }

            synchronized (fence) {
                if (active != session) return;
                inFlight = null;
                if (result instanceof OutboxDeliveryClient.Unauthorized) {
                    publish(session, settled(counts, PENDING), counts);
                    requestRenewal(session, session.access().token());
                    return;
                }
                if (result instanceof OutboxDeliveryClient.RetryLater later) {
                    backOff(session, counts, later.delay(), true);
                    return;
                }
                if (result instanceof OutboxDeliveryClient.TransportFailure) {
                    backOff(session, counts, nextDelay(), false);
                    return;
                }
                if (result instanceof OutboxDeliveryClient.TerminalFailure failure) {
                    store.fail(request, failure.errorCode());
                } else if (store.acknowledge(request, result)) {
                    listener.reload(session.binding());
                }
                clearBackoff();
            }
            trigger();
        } catch (RuntimeException failure) {
            synchronized (fence) {
                if (active == session) {
                    inFlight = null;
                    backOff(session, counts, nextDelay(), false);
                }
            }
        }
    }

    private boolean hasUsableAccess(Account access) {
        return access != null
                && access.token() != null
                && !access.token().isBlank()
                && access.expiresAt() != null
                && access.expiresAt().isAfter(Instant.now())
                && !access.token().equals(rejectedToken);
    }

    private void requestRenewal(Session session, String token) {
        if (renewalRequested) return;
        renewalRequested = true;
        rejectedToken = token;
        listener.renew(session.binding(), token);
    }

    private SyncStatus.State settled(Counts counts, SyncStatus.State otherwise) {
        if (counts.failed() + counts.blocked() > 0) return ATTENTION_NEEDED;
        return otherwise == SYNCED && counts.pending() > 0 ? PENDING : otherwise;
    }

    private void publish(Session session, SyncStatus.State state, Counts counts) {
        listener.status(session.binding(), new SyncStatus(state, counts.pending(), counts.failed(), counts.blocked()));
    }

    private Duration nextDelay() {
        failures = Math.min(failures + 1, 6);
        return Duration.ofSeconds(Math.min(60, 1L << failures));
    }

    private void backOff(Session session, Counts counts, Duration delay, boolean serverRequested) {
        if (retry == null) {
            retryAfterServer = serverRequested;
            retry = worker.schedule(() -> {
                synchronized (fence) {
                    retry = null;
                    retryAfterServer = false;
                }
                // A trigger might already be queued for a replacement session.
                trigger();
            }, delay.toSeconds(), TimeUnit.SECONDS);
        }
        publish(session, settled(counts, OFFLINE), counts);
    }

    private void clearBackoff() {
        failures = 0;
        retryAfterServer = false;
        if (retry != null) {
            retry.cancel(false);
            retry = null;
        }
    }

    private void cancelRequest() {
        if (inFlight != null) {
            inFlight.cancel(true);
            inFlight = null;
        }
    }

    private void reset() {
        cancelRequest();
        clearBackoff();
        rejectedToken = null;
        renewalRequested = false;
    }

    @Override
    public void close() {
        synchronized (fence) {
            closed = true;
            reset();
            active = null;
        }
        worker.shutdownNow();
        client.close();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
