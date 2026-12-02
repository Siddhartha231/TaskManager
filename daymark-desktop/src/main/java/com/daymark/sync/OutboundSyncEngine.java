package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.persistence.SQLiteChangePageStore.ApplyResult;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.persistence.SQLiteOutboxStore.Counts;
import com.daymark.sync.OutboxDeliveryClient.DeliveryResult;
import com.daymark.sync.OutboxDeliveryClient.Request;

import java.time.Clock;
import java.time.DateTimeException;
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

/** Serializes account push and pull. Session switches cancel requests and fence their results. */
public final class OutboundSyncEngine implements AutoCloseable {
    static final int PUSH_BATCH = 8;
    static final int PULL_BATCH = 4;
    public static final Duration DEFAULT_IDLE_POLL = Duration.ofSeconds(30);
    private static final Duration MAX_WAKE_DELAY = Duration.ofDays(1);

    public record Binding(long sessionVersion, long syncAccountId, String apiOrigin, UUID accountUuid) { }

    /** Callbacks run on the worker. A UI listener must dispatch and recheck its binding. */
    public interface Listener {
        void status(Binding binding, SyncStatus status);
        void reload(Binding binding);
        void renew(Binding binding, String rejectedToken);
    }

    private final SQLiteOutboxStore outbox;
    private final SQLiteChangePageStore pages;
    private final OutboxDeliveryClient deliveryClient;
    private final ChangeFeedClient feedClient;
    private final Listener listener;
    private final Clock clock;
    private final Duration idlePoll;
    private final ScheduledExecutorService worker;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Object fence = new Object();
    private volatile boolean closed;

    // Guarded by fence. Never wait for an HTTP response with the lock held.
    private Session active;
    private CompletableFuture<?> inFlight;
    private ScheduledFuture<?> wake;
    private long wakeVersion;
    private final RetryWindow pushRetry = new RetryWindow();
    private final RetryWindow pullRetry = new RetryWindow();
    private String rejectedToken;
    private boolean renewalRequested;
    private boolean caughtUp;
    private boolean pullRequested;
    private Instant nextPoll = Instant.MIN;
    private String pullError;
    private SyncStatus lastStatus;

    private record Session(Binding binding, Account access) {
        @Override public String toString() { return binding.toString(); }
    }

    public OutboundSyncEngine(SQLiteOutboxStore outbox, SQLiteChangePageStore pages,
                              OutboxDeliveryClient deliveryClient, ChangeFeedClient feedClient, Listener listener) {
        this(outbox, pages, deliveryClient, feedClient, listener, Clock.systemUTC(), DEFAULT_IDLE_POLL,
                Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "daymark-sync");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    /** The engine owns the supplied single-thread executor and both HTTP clients. */
    public OutboundSyncEngine(SQLiteOutboxStore outbox, SQLiteChangePageStore pages,
                              OutboxDeliveryClient deliveryClient, ChangeFeedClient feedClient, Listener listener,
                              Clock clock, Duration idlePoll, ScheduledExecutorService worker) {
        this.outbox = Objects.requireNonNull(outbox);
        this.pages = Objects.requireNonNull(pages);
        this.deliveryClient = Objects.requireNonNull(deliveryClient);
        this.feedClient = Objects.requireNonNull(feedClient);
        this.listener = Objects.requireNonNull(listener);
        this.clock = Objects.requireNonNull(clock);
        this.worker = Objects.requireNonNull(worker);
        if (idlePoll.isZero() || idlePoll.isNegative()) throw new IllegalArgumentException("Positive idle poll required");
        this.idlePoll = idlePoll;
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
                cancelWake();
                if (access != null && !Objects.equals(access.token(), rejectedToken)) {
                    rejectedToken = null;
                    renewalRequested = false;
                    pushRetry.clearLocal();
                    pullRetry.clearLocal();
                }
            } else {
                return;
            }
            active = new Session(binding, access);
            pullRequested = true;
        }
        trigger();
    }

    public void deactivate() {
        synchronized (fence) {
            reset();
            active = null;
        }
    }

    public boolean isCurrent(Binding binding) {
        synchronized (fence) {
            return active != null && active.binding().equals(binding);
        }
    }

    /** Safe to call from a database after-commit hook without taking the session lock. */
    public void trigger() {
        if (!closed && queued.compareAndSet(false, true)) {
            try {
                worker.execute(() -> {
                    queued.set(false);
                    runTurn();
                });
            } catch (RejectedExecutionException shutdown) {
                queued.set(false);
            }
        }
    }

    public void triggerManualSync() {
        synchronized (fence) {
            if (active == null) return;
            pushRetry.clearLocal();
            pullRetry.clearLocal();
            pullError = null;
            pullRequested = true;
        }
        trigger();
    }

    private void runTurn() {
        Session session;
        synchronized (fence) {
            session = active;
        }
        if (session == null) return;

        Counts counts = new Counts(0, 0, 0);
        try {
            counts = outbox.counts(session.binding().syncAccountId());
            for (int i = 0; i < PUSH_BATCH; i++) {
                if (!pushOne(session, counts)) break;
            }
            for (int i = 0; i < PULL_BATCH; i++) {
                if (!pullOne(session, counts)) break;
            }
            counts = outbox.counts(session.binding().syncAccountId());
            synchronized (fence) {
                if (active == session) settle(session, counts);
            }
        } catch (RuntimeException storageFailure) {
            synchronized (fence) {
                if (active != session) return;
                pushRetry.deferLocal(clock.instant());
                pullRetry.deferLocal(clock.instant());
                publish(session, issueOr(counts, OFFLINE), counts);
                scheduleWake(pushRetry.readyAt.isBefore(pullRetry.readyAt) ? pushRetry.readyAt : pullRetry.readyAt);
            }
        }
    }

    private boolean pushOne(Session session, Counts counts) {
        CompletableFuture<DeliveryResult> response;
        Request request;
        synchronized (fence) {
            if (!canSend(session, pushRetry)) return false;
            request = outbox.peek(session.binding().syncAccountId());
            if (request == null) return false;
            publish(session, issueOr(counts, SYNCING), counts);
            Account access = session.access();
            inFlight = response = deliveryClient.send(session.binding().apiOrigin(), access.token(), request);
        }
        DeliveryResult result = await(response, new OutboxDeliveryClient.TransportFailure());
        synchronized (fence) {
            if (active != session || result == null) return false;
            inFlight = null;
            switch (result) {
                case OutboxDeliveryClient.Unauthorized ignored -> requestRenewal(session);
                case OutboxDeliveryClient.RetryLater later -> pushRetry.defer(clock.instant(), later.delay());
                case OutboxDeliveryClient.TransportFailure ignored -> pushRetry.deferLocal(clock.instant());
                case OutboxDeliveryClient.TerminalFailure failure -> {
                    outbox.fail(request, failure.errorCode());
                    pushRetry.clear();
                    return true;
                }
                default -> {
                    if (outbox.acknowledge(request, result)) listener.reload(session.binding());
                    pushRetry.clear();
                    pullRequested = true;
                    return true;
                }
            }
            return false;
        }
    }

    private boolean pullOne(Session session, Counts counts) {
        CompletableFuture<ChangeFeedClient.Result> response;
        long accountId = session.binding().syncAccountId();
        String cursor;
        synchronized (fence) {
            if (!canSend(session, pullRetry) || pullError != null || clock.instant().isBefore(pullDue())) return false;
            cursor = pages.readCursor(accountId);
            publish(session, issueOr(counts, SYNCING), counts);
            pullRequested = false;
            inFlight = response = feedClient.fetch(session.binding().apiOrigin(), session.access().token(), cursor,
                    ChangeFeedClient.DEFAULT_LIMIT);
        }
        ChangeFeedClient.Result result = await(response, new ChangeFeedClient.TransportFailure());
        synchronized (fence) {
            if (active != session || result == null) return false;
            inFlight = null;
            switch (result) {
                case ChangeFeedClient.Page received -> {
                    ChangePage page = received.page();
                    ApplyResult applied = pages.applyPage(accountId, () -> active == session, cursor, page,
                            () -> listener.reload(session.binding()));
                    pullRetry.clear();
                    caughtUp = applied == ApplyResult.APPLIED && !page.hasMore();
                    nextPoll = deadline(clock.instant(), idlePoll);
                    return !caughtUp;
                }
                case ChangeFeedClient.Unauthorized ignored -> requestRenewal(session);
                case ChangeFeedClient.RetryLater later -> pullRetry.defer(clock.instant(), later.delay());
                case ChangeFeedClient.TransportFailure ignored -> pullRetry.deferLocal(clock.instant());
                case ChangeFeedClient.InvalidCursor ignored -> pausePull(accountId, cursor, "invalid_cursor");
                case ChangeFeedClient.Terminal terminal -> pausePull(accountId, cursor, terminal.code());
            }
            caughtUp = false;
            return false;
        }
    }

    private void pausePull(long accountId, String cursor, String errorCode) {
        if (Objects.equals(cursor, pages.readCursor(accountId))) pullError = errorCode;
    }

    private static <T> T await(CompletableFuture<T> response, T onFailure) {
        try {
            return response.get();
        } catch (CancellationException cancelled) {
            return null;
        } catch (ExecutionException failure) {
            return onFailure;
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private boolean canSend(Session session, RetryWindow retry) {
        return active == session && hasUsableAccess(session.access()) && !retry.isWaiting(clock.instant());
    }

    private boolean hasUsableAccess(Account access) {
        return access != null && access.token() != null && !access.token().isBlank() && access.expiresAt() != null
                && access.expiresAt().isAfter(clock.instant()) && !access.token().equals(rejectedToken);
    }

    private void requestRenewal(Session session) {
        if (renewalRequested) return;
        renewalRequested = true;
        rejectedToken = session.access() == null ? null : session.access().token();
        listener.renew(session.binding(), rejectedToken);
    }

    private Instant pullDue() {
        return pullRequested || !caughtUp ? Instant.MIN : nextPoll;
    }

    private void settle(Session session, Counts counts) {
        if (!hasUsableAccess(session.access())) {
            cancelWake();
            publish(session, issueOr(counts, OFFLINE), counts);
            requestRenewal(session);
            return;
        }

        Instant now = clock.instant();
        boolean pushPending = counts.pending() > 0;
        boolean pullPaused = pullError != null;
        Instant pushAt = pushPending ? pushRetry.readyAt : Instant.MAX;
        Instant pullAt = pullPaused ? Instant.MAX : latest(pullDue(), pullRetry.readyAt);
        boolean doingWork = !now.isBefore(pushAt) || !now.isBefore(pullAt);
        boolean waitingForRetry = (pushPending && pushRetry.isWaiting(now))
                || (!pullPaused && pullRetry.isWaiting(now));
        SyncStatus.State state = doingWork ? SYNCING : waitingForRetry ? OFFLINE : SYNCED;
        publish(session, issueOr(counts, state), counts);
        scheduleWake(pushAt.isBefore(pullAt) ? pushAt : pullAt);
    }

    private SyncStatus.State issueOr(Counts counts, SyncStatus.State otherwise) {
        return pullError != null || counts.failed() > 0 || counts.blocked() > 0 ? ATTENTION_NEEDED : otherwise;
    }

    private void publish(Session session, SyncStatus.State state, Counts counts) {
        SyncStatus status = new SyncStatus(state, counts.pending(), counts.failed(), counts.blocked(), pullError);
        if (!status.equals(lastStatus)) {
            lastStatus = status;
            listener.status(session.binding(), status);
        }
    }

    private void scheduleWake(Instant when) {
        cancelWake();
        if (when.equals(Instant.MAX)) return;
        Instant now = clock.instant();
        if (!now.isBefore(when)) {
            trigger();
            return;
        }
        long version = wakeVersion;
        Duration delay = Duration.between(now, when);
        if (delay.compareTo(MAX_WAKE_DELAY) > 0) delay = MAX_WAKE_DELAY;
        long millis = Math.max(1, delay.toMillis());
        wake = worker.schedule(() -> {
            synchronized (fence) {
                if (wakeVersion != version) return;
                wake = null;
                trigger();
            }
        }, millis, TimeUnit.MILLISECONDS);
    }

    private void cancelWake() {
        wakeVersion++;
        if (wake != null) {
            wake.cancel(false);
            wake = null;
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
        cancelWake();
        pushRetry.clear();
        pullRetry.clear();
        rejectedToken = null;
        renewalRequested = false;
        caughtUp = false;
        pullRequested = false;
        nextPoll = Instant.MIN;
        pullError = null;
        lastStatus = null;
    }

    private static Instant latest(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }

    private static Instant deadline(Instant now, Duration delay) {
        try {
            return now.plus(delay);
        } catch (ArithmeticException | DateTimeException overflow) {
            return Instant.MAX;
        }
    }

    private static final class RetryWindow {
        private Instant readyAt = Instant.MIN;
        private boolean serverRequested;
        private int failures;

        boolean isWaiting(Instant now) {
            return now.isBefore(readyAt);
        }

        void defer(Instant now, Duration delay) {
            serverRequested = true;
            readyAt = deadline(now, delay);
        }

        void deferLocal(Instant now) {
            if (serverRequested && isWaiting(now)) return;
            serverRequested = false;
            failures = Math.min(failures + 1, 6);
            readyAt = deadline(now, Duration.ofSeconds(Math.min(60, 1L << failures)));
        }

        void clearLocal() {
            if (!serverRequested) clear();
        }

        void clear() {
            readyAt = Instant.MIN;
            serverRequested = false;
            failures = 0;
        }
    }

    @Override
    public void close() {
        synchronized (fence) {
            closed = true;
            reset();
            active = null;
        }
        worker.shutdownNow();
        deliveryClient.close();
        feedClient.close();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
