package com.daymark.http;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Bounds a Java 21 HTTP response before it is accumulated in memory. */
public final class BoundedBody {
    private BoundedBody() { }

    public static HttpResponse.BodyHandler<byte[]> bytes(int limit) {
        return bytes(limit, () -> { });
    }

    /** Signals an exceeded limit before cancelling the body subscription. */
    public static HttpResponse.BodyHandler<byte[]> bytes(int limit, Runnable onOverflow) {
        Objects.requireNonNull(onOverflow);
        return ignored -> new BodySubscriber(limit, onOverflow);
    }

    private static final class BodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private final Runnable onOverflow;
        private Flow.Subscription subscription;
        private int remaining;
        private boolean done;

        private BodySubscriber(int limit, Runnable onOverflow) {
            remaining = limit;
            this.onOverflow = onOverflow;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (done) {
                return;
            }
            for (ByteBuffer item : items) {
                if (item.remaining() > remaining) {
                    onOverflow.run();
                    subscription.cancel();
                    onError(new IOException("HTTP response exceeded its size limit."));
                    return;
                }
                remaining -= item.remaining();
            }
            body.onNext(items);
        }

        @Override
        public void onError(Throwable failure) {
            if (!done) {
                done = true;
                body.onError(failure);
            }
        }

        @Override
        public void onComplete() {
            if (!done) {
                done = true;
                body.onComplete();
            }
        }
    }
}
