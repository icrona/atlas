package dev.atlas.payments.integration;

import static dev.atlas.payments.integration.PaymentsHarness.assertFails;
import static dev.atlas.payments.integration.PaymentsHarness.marketplace;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.payments.v1.PaymentsServiceGrpc;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerProperties;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.grpc.server.GlobalServerInterceptor;

class ConnectionAgeAndCapTest {

    @Test
    void acceptance42_slice4_aConnectionIsEndedAfterItsAgeAndNoCallFails() throws Exception {
        var connections = ConcurrentHashMap.<String>newKeySet();
        try (var harness = PaymentsHarness.start(
                        List.of("--PAYMENTS_GRPC_MAX_CONNECTION_AGE=1s"), seeingConnections(connections));
                var clients = Executors.newFixedThreadPool(4)) {
            // A repeat of a registration: one short transaction each.
            var request = marketplace(UUID.randomUUID(), 1, 1);
            harness.asOperator().registerMarketplace(request);
            var calls = new AtomicInteger();
            var end = System.nanoTime() + Duration.ofSeconds(6).toNanos();
            var running = new ArrayList<CompletableFuture<?>>();
            for (int i = 0; i < 4; i++) {
                running.add(CompletableFuture.runAsync(
                        () -> {
                            while (System.nanoTime() < end) {
                                // Throws, and so fails the test, when a call fails. One channel, no retry of its own.
                                harness.asOperator().registerMarketplace(request);
                                calls.incrementAndGet();
                            }
                        },
                        clients));
            }
            CompletableFuture.allOf(running.toArray(CompletableFuture[]::new)).get(90, TimeUnit.SECONDS);

            assertThat(calls.get()).isPositive();
            assertThat(connections).as("connections that served calls").hasSizeGreaterThanOrEqualTo(3);
        }
    }

    @Test
    void acceptance42_slice4_aCallAboveTheCapIsRefusedBeforeAnyWork() throws Exception {
        var entered = new AtomicInteger();
        var release = new CountDownLatch(1);
        try (var harness = PaymentsHarness.start(List.of("--PAYMENTS_GRPC_MAX_CALLS_IN_FLIGHT=2"))) {
            harness.ledger.before = call -> {
                entered.incrementAndGet();
                try {
                    assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try {
                var token = TestTokens.bearer(TestTokens.from("edge-api").sign());
                var future = PaymentsServiceGrpc.newFutureStub(harness.channel).withInterceptors(token);
                var held = List.of(
                        future.registerMarketplace(marketplace(UUID.randomUUID(), 1, 1)),
                        future.registerMarketplace(marketplace(UUID.randomUUID(), 1, 1)));
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (entered.get() < 2) {
                    assertThat(System.nanoTime()).as("both calls are in flight").isLessThan(deadline);
                    Thread.sleep(20);
                }

                assertFails(
                        () -> harness.asOperator().registerMarketplace(marketplace(UUID.randomUUID(), 1, 1)),
                        Status.Code.RESOURCE_EXHAUSTED,
                        "OVERLOADED");
                // Not even the token is looked at: this call has none.
                assertFails(
                        () -> harness.bare().registerMarketplace(marketplace(UUID.randomUUID(), 1, 1)),
                        Status.Code.RESOURCE_EXHAUSTED,
                        "OVERLOADED");
                assertThat(entered.get()).as("calls that reached the ledger").isEqualTo(2);
                assertThat(HealthGrpc.newBlockingStub(harness.channel)
                                .withDeadlineAfter(30, TimeUnit.SECONDS)
                                .check(HealthCheckRequest.getDefaultInstance())
                                .getStatus())
                        .isEqualTo(HealthCheckResponse.ServingStatus.SERVING);

                // A caller that gives up leaves its place to the next one.
                held.getFirst().cancel(true);
                release.countDown();
                held.getLast().get(30, TimeUnit.SECONDS);
                // One after the other, far more often than the cap: every place comes back.
                for (int i = 0; i < 20; i++) {
                    harness.asOperator().registerMarketplace(marketplace(UUID.randomUUID(), 1, 1));
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void slice4_aConnectionLastsFiveMinutesUnlessSetOtherwise() {
        try (var harness = PaymentsHarness.start()) {
            assertThat(harness.payments
                            .getBean(GrpcServerProperties.class)
                            .getKeepalive()
                            .getConnection()
                            .getMaxAge())
                    .isEqualTo(Duration.ofMinutes(5));
        }
    }

    /** Notes the client's address of each call: a new connection has a new port. */
    private static ApplicationContextInitializer<GenericApplicationContext> seeingConnections(Set<String> seen) {
        return context -> context.registerBean(SeenConnections.class, () -> new SeenConnections(seen));
    }

    @GlobalServerInterceptor
    static final class SeenConnections implements ServerInterceptor {

        private final Set<String> seen;

        SeenConnections(Set<String> seen) {
            this.seen = seen;
        }

        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(
                ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            seen.add(String.valueOf(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)));
            return next.startCall(call, headers);
        }
    }
}
