package dev.atlas.payments.integration;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.contracts.ledger.v1.OpenAccountResponse;
import dev.atlas.libs.token.InternalClaims;
import dev.atlas.libs.token.InternalTokenVerifier;
import dev.atlas.libs.token.TokenKeys;
import dev.atlas.libs.token.TokenRefusedException;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The ledger as payments sees it: it checks the token with the shared verifier, opens an account once for each key,
 * and refuses a key that comes again with another body. A test can make it fail or wait.
 */
final class FakeLedger implements AutoCloseable {

    /** One call as it arrived. {@code deadline} is what was left of it; it and {@code traceparent} may be null. */
    record Call(OpenAccountRequest request, InternalClaims claims, Duration deadline, String traceparent) {}

    private record Opened(OpenAccountRequest request, String accountId) {}

    private static final Context.Key<InternalClaims> CLAIMS = Context.key("claims");
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static final Context.Key<String> TRACE = Context.key("traceparent");
    private static final Metadata.Key<String> TRACEPARENT =
            Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

    final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, Opened> accounts = new ConcurrentHashMap<>();
    private final Server server;
    /** Run before an account is opened. What it throws is the answer. */
    volatile Consumer<Call> before = call -> {};

    FakeLedger() {
        this(0);
    }

    FakeLedger(int port) {
        var verifier = new InternalTokenVerifier(
                "ledger",
                Map.of("payments", TokenKeys.publicKey("test", TestTokens.devValue("LEDGER_PAYMENTS_PUBLIC_KEY"))),
                Clock.systemUTC());
        ServerInterceptor tokens = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
                try {
                    var header = headers.get(AUTHORIZATION);
                    var claims = verifier.verify(header == null ? "" : header.substring("Bearer ".length()));
                    var context =
                            Context.current().withValue(CLAIMS, claims).withValue(TRACE, headers.get(TRACEPARENT));
                    return Contexts.interceptCall(context, call, headers, next);
                } catch (TokenRefusedException e) {
                    call.close(Status.UNAUTHENTICATED, new Metadata());
                    return new ServerCall.Listener<>() {};
                }
            }
        };
        try {
            server = ServerBuilder.forPort(port)
                    .addService(ServerInterceptors.intercept(new Service(), tokens))
                    .build()
                    .start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String address() {
        return "localhost:" + server.getPort();
    }

    int port() {
        return server.getPort();
    }

    /** The accounts that were opened, by their keys. */
    Map<String, String> accounts() {
        var opened = new ConcurrentHashMap<String, String>();
        accounts.forEach((key, account) -> opened.put(key, account.accountId()));
        return opened;
    }

    @Override
    public void close() {
        server.shutdownNow();
        try {
            server.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class Service extends LedgerServiceGrpc.LedgerServiceImplBase {

        @Override
        public void openAccount(OpenAccountRequest request, StreamObserver<OpenAccountResponse> response) {
            var deadline = Optional.ofNullable(Context.current().getDeadline())
                    .map(d -> Duration.ofNanos(d.timeRemaining(TimeUnit.NANOSECONDS)))
                    .orElse(null);
            var call = new Call(request, CLAIMS.get(), deadline, TRACE.get());
            calls.add(call);
            try {
                before.accept(call);
            } catch (RuntimeException e) {
                response.onError(e);
                return;
            }
            var opened = accounts.computeIfAbsent(
                    request.getIdempotencyKey(),
                    key -> new Opened(request, UUID.randomUUID().toString()));
            if (!opened.request().equals(request)) {
                response.onError(Status.ALREADY_EXISTS.asRuntimeException());
                return;
            }
            response.onNext(OpenAccountResponse.newBuilder()
                    .setAccountId(opened.accountId())
                    .build());
            response.onCompleted();
        }
    }
}
