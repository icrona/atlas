package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.LedgerUnderTest.BANK_SAFEGUARDING_ID;
import static dev.atlas.ledger.integration.LedgerUnderTest.balanceOf;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.adapter.in.scheduler.JobScheduler;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerProperties;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.grpc.server.GlobalServerInterceptor;

class ConnectionAgeAndCapTest {

    @Test
    void acceptance42_slice3_aConnectionIsEndedAfterItsAgeAndNoCallFails() throws Exception {
        var connections = ConcurrentHashMap.<String>newKeySet();
        try (var database = LedgerUnderTest.startDatabase()) {
            LedgerUnderTest.migrate(database);
            try (var ledger = LedgerUnderTest.serve(
                            database, List.of("--LEDGER_GRPC_MAX_CONNECTION_AGE=1s"), seeingConnections(connections));
                    var clients = Executors.newFixedThreadPool(4)) {
                // One channel with no retry of its own, used without a pause across many ages.
                var channel = LedgerUnderTest.channel(ledger);
                try {
                    var stub =
                            LedgerServiceGrpc.newBlockingStub(channel).withInterceptors(TestTokens.asTheRightCaller());
                    var calls = new AtomicInteger();
                    var end = System.nanoTime() + Duration.ofSeconds(6).toNanos();
                    var running = new ArrayList<CompletableFuture<?>>();
                    for (int i = 0; i < 4; i++) {
                        running.add(CompletableFuture.runAsync(
                                () -> {
                                    while (System.nanoTime() < end) {
                                        // Throws, and so fails the test, when a call fails.
                                        stub.withDeadlineAfter(30, TimeUnit.SECONDS)
                                                .getBalance(balanceOf(BANK_SAFEGUARDING_ID));
                                        calls.incrementAndGet();
                                    }
                                },
                                clients));
                    }
                    CompletableFuture.allOf(running.toArray(CompletableFuture[]::new))
                            .get(90, TimeUnit.SECONDS);

                    assertThat(calls.get()).isPositive();
                    assertThat(connections).as("connections that served calls").hasSizeGreaterThanOrEqualTo(3);
                } finally {
                    channel.shutdownNow();
                }
            }
        }
    }

    @Test
    void acceptance42_slice3_aCallAboveTheCapIsRefusedBeforeAnyWork() throws Exception {
        var entered = new AtomicInteger();
        var release = new CountDownLatch(1);
        try (var database = LedgerUnderTest.startDatabase()) {
            LedgerUnderTest.migrate(database);
            try (var ledger = LedgerUnderTest.serve(
                    database, List.of("--LEDGER_GRPC_MAX_CALLS_IN_FLIGHT=2"), holding(entered, release))) {
                var channel = LedgerUnderTest.channel(ledger);
                try {
                    var future =
                            LedgerServiceGrpc.newFutureStub(channel).withInterceptors(TestTokens.asTheRightCaller());
                    var held = List.of(
                            future.getBalance(balanceOf(BANK_SAFEGUARDING_ID)),
                            future.getBalance(balanceOf(BANK_SAFEGUARDING_ID)));
                    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (entered.get() < 2) {
                        assertThat(System.nanoTime())
                                .as("both calls are in flight")
                                .isLessThan(deadline);
                        Thread.sleep(20);
                    }
                    var bare = LedgerServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
                    var stub = bare.withInterceptors(TestTokens.asTheRightCaller());

                    PostingHarness.assertFails(
                            () -> stub.getBalance(balanceOf(BANK_SAFEGUARDING_ID)),
                            Status.Code.RESOURCE_EXHAUSTED,
                            "OVERLOADED");
                    // Not even the token is looked at: this call has none.
                    PostingHarness.assertFails(
                            () -> bare.getBalance(balanceOf(BANK_SAFEGUARDING_ID)),
                            Status.Code.RESOURCE_EXHAUSTED,
                            "OVERLOADED");
                    assertThat(entered.get()).as("calls that reached the store").isEqualTo(2);
                    assertThat(HealthGrpc.newBlockingStub(channel)
                                    .withDeadlineAfter(30, TimeUnit.SECONDS)
                                    .check(HealthCheckRequest.getDefaultInstance())
                                    .getStatus())
                            .isEqualTo(HealthCheckResponse.ServingStatus.SERVING);

                    // A caller that gives up leaves its place to the next one.
                    held.getFirst().cancel(true);
                    release.countDown();
                    assertThat(held.getLast().get(30, TimeUnit.SECONDS).getType())
                            .isEqualTo("BANK_SAFEGUARDING");
                    // One after the other, far more often than the cap: every place comes back.
                    for (int i = 0; i < 50; i++) {
                        stub.getBalance(balanceOf(BANK_SAFEGUARDING_ID));
                    }
                } finally {
                    release.countDown();
                    channel.shutdownNow();
                }
            }
        }
    }

    @Test
    void slice3_aConnectionLastsFiveMinutesUnlessSetOtherwise() {
        try (var database = LedgerUnderTest.startDatabase()) {
            LedgerUnderTest.migrate(database);
            try (var ledger = LedgerUnderTest.serve(database)) {
                assertThat(ledger.getBean(GrpcServerProperties.class)
                                .getKeepalive()
                                .getConnection()
                                .getMaxAge())
                        .isEqualTo(Duration.ofMinutes(5));
            }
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

    /** Holds every call of a request in the middle of its unit of work, until released. */
    private static ApplicationContextInitializer<GenericApplicationContext> holding(
            AtomicInteger entered, CountDownLatch release) {
        BeanPostProcessor hold = new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof PlatformUnitOfWork units)) {
                    return bean;
                }
                return new PlatformUnitOfWork() {
                    @Override
                    public <T> T execute(Function<LedgerSession, T> work) {
                        if (!Thread.currentThread().getName().startsWith(JobScheduler.THREAD_PREFIX)) {
                            entered.incrementAndGet();
                            try {
                                assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(e);
                            }
                        }
                        return units.execute(work);
                    }
                };
            }
        };
        return context -> context.getBeanFactory().addBeanPostProcessor(hold);
    }
}
