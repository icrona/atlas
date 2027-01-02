package dev.atlas.ledger.adapter.in.grpc;

import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The cap on calls in flight of one instance (architecture, section 7.3). A call above it is answered
 * {@code RESOURCE_EXHAUSTED}, which callers do not retry, before anything is done for it. It stands in front of the
 * token check. Health checks are not counted, so that a full instance still says that it is alive.
 */
public final class CallsInFlightCap implements ServerInterceptor {

    private static final String HEALTH_SERVICE = "grpc.health.v1.Health";

    private final Semaphore free;

    public CallsInFlightCap(int cap) {
        if (cap < 1) {
            throw new IllegalArgumentException("The cap on calls in flight is at least 1");
        }
        this.free = new Semaphore(cap);
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
            ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
        if (HEALTH_SERVICE.equals(call.getMethodDescriptor().getServiceName())) {
            return next.startCall(call, headers);
        }
        if (!free.tryAcquire()) {
            var refused = GrpcFailures.withCode(
                    Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED", "The ledger has too many calls in flight");
            var trailers = refused.getTrailers();
            call.close(refused.getStatus(), trailers == null ? new Metadata() : trailers);
            return new ServerCall.Listener<>() {};
        }
        // Given back once, by whichever comes first.
        var held = new AtomicBoolean(true);
        Runnable done = () -> {
            if (held.compareAndSet(true, false)) {
                free.release();
            }
        };
        var counted = new SimpleForwardingServerCall<Q, R>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                // Before the answer leaves, so that the caller's next call finds the place free.
                done.run();
                super.close(status, trailers);
            }
        };
        ServerCall.Listener<Q> listener = null;
        try {
            listener = next.startCall(counted, headers);
        } finally {
            // An Error too must not keep the place for good.
            if (listener == null) {
                done.run();
            }
        }
        // A call that the caller gave up is never closed by this side.
        return new SimpleForwardingServerCallListener<Q>(listener) {
            @Override
            public void onCancel() {
                try {
                    super.onCancel();
                } finally {
                    done.run();
                }
            }

            @Override
            public void onComplete() {
                try {
                    super.onComplete();
                } finally {
                    done.run();
                }
            }
        };
    }
}
