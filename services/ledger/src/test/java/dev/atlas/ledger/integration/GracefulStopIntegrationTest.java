package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.LedgerUnderTest.BANK_SAFEGUARDING_ID;
import static dev.atlas.ledger.integration.LedgerUnderTest.balanceOf;
import static dev.atlas.ledger.integration.LedgerUnderTest.get;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.adapter.in.scheduler.JobScheduler;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.grpc.server.autoconfigure.GrpcServerProperties;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;

class GracefulStopIntegrationTest {

    private final CountDownLatch inFlight = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @Test
    void aCallInFlightWhenTheServiceStopsStillGetsItsAnswer() throws IOException, InterruptedException {
        try (var database = LedgerUnderTest.startDatabase()) {
            LedgerUnderTest.migrate(database);
            var ledger = LedgerUnderTest.serve(database, holdingEveryRead());
            var channel = LedgerUnderTest.channel(ledger);
            try {
                // The time that calls in flight are given, as the running server has it.
                assertThat(ledger.getBean(GrpcServerProperties.class)
                                .getShutdown()
                                .getGracePeriod())
                        .isEqualTo(Duration.ofSeconds(25));
                var port = LedgerUnderTest.opsPort(ledger);
                var answer = LedgerServiceGrpc.newFutureStub(channel)
                        .withInterceptors(TestTokens.asTheRightCaller())
                        .withDeadlineAfter(60, TimeUnit.SECONDS)
                        .getBalance(balanceOf(BANK_SAFEGUARDING_ID));
                assertThat(inFlight.await(30, TimeUnit.SECONDS)).isTrue();

                // Closing the context is what the JVM's shutdown hook does on SIGTERM.
                var stop = CompletableFuture.runAsync(ledger::close);

                awaitNotReady(port);
                assertThat(answer.isDone()).isFalse();
                assertThat(stop.isDone()).isFalse();

                release.countDown();

                assertThat(answer)
                        .succeedsWithin(30, TimeUnit.SECONDS)
                        .satisfies(response -> assertThat(response.getType()).isEqualTo("BANK_SAFEGUARDING"));
                assertThat(stop).succeedsWithin(30, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                channel.shutdownNow();
                ledger.close();
            }
        }
    }

    private static void awaitNotReady(int port) throws IOException, InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (get(port, "/readyz") != 503) {
            assertThat(System.nanoTime()).as("/readyz turned 503 in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    /** Wraps the unit of work so that a call can be held in the middle while the service is told to stop. */
    private ApplicationContextInitializer<GenericApplicationContext> holdingEveryRead() {
        BeanPostProcessor hold = new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof PlatformUnitOfWork units)) {
                    return bean;
                }
                return new PlatformUnitOfWork() {
                    @Override
                    public <T> T execute(Function<LedgerSession, T> work) {
                        // The scheduled jobs use the unit of work too, and are not the call under test.
                        if (Thread.currentThread().getName().startsWith(JobScheduler.THREAD_PREFIX)) {
                            return units.execute(work);
                        }
                        inFlight.countDown();
                        try {
                            assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        // Read after the stop began: the pool must still be open.
                        return units.execute(work);
                    }
                };
            }
        };
        return context -> context.getBeanFactory().addBeanPostProcessor(hold);
    }
}
