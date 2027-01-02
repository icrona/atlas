package dev.atlas.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

/** The order of sending and marking, with a producer whose acknowledgements the test gives by hand. */
class OutboxRelayTest {

    // The relay makes a producer when it needs one, and closes it after a failure.
    private final List<MockProducer<String, byte[]>> producers = new CopyOnWriteArrayList<>();
    private final Table table = new Table();
    private final AtomicBoolean leading = new AtomicBoolean(true);
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private final SdkMeterProvider meters =
            SdkMeterProvider.builder().registerMetricReader(metrics).build();
    private boolean acknowledgeAtOnce;
    private final OutboxRelay relay = new OutboxRelay(
            new OutboxRelay.Settings("topic", Duration.ofSeconds(5), "relay"),
            table,
            row -> new EventEnvelope(new String(row.payload(), StandardCharsets.UTF_8), "Happened"),
            () -> {
                var producer =
                        new MockProducer<>(acknowledgeAtOnce, null, new StringSerializer(), new ByteArraySerializer());
                producers.add(producer);
                return producer;
            },
            new OutboxRelay.Lead(leading::get, () -> {}, () -> {}),
            meters.get("test"));

    @Test
    void theSecondEventOfAKeyIsSentOnlyWhenTheFirstIsAcknowledged() throws Exception {
        table.add("a", "b", "a");
        var pass = CompletableFuture.supplyAsync(relay::relayOnce);

        var producer = await(0, 2);
        Thread.sleep(100);
        assertThat(producer.history()).extracting(ProducerRecord::key).containsExactly("a", "b");
        assertThat(table.published).as("marked before any acknowledgement").isEmpty();
        producer.completeNext();
        producer.completeNext();
        await(0, 3);
        assertThat(table.published).as("marked while a send of the pass waits").isEmpty();
        producer.completeNext();

        assertThat(pass.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.PUBLISHED);
        assertThat(table.published).containsExactlyElementsOf(table.ids());
    }

    @Test
    void onlyTheRowsBeforeTheFirstFailureAreMarked() throws Exception {
        table.add("a", "b", "c");
        var pass = CompletableFuture.supplyAsync(relay::relayOnce);

        var producer = await(0, 3);
        producer.completeNext();
        producer.errorNext(new TimeoutException("no broker"));

        assertThat(pass.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.RETRY);
        assertThat(table.published).containsExactly(table.ids().getFirst());
        // What was still waiting in that producer cannot go out later.
        assertThat(producer.closed()).isTrue();
    }

    @Test
    void behindARowThatCanNeverBeSentNothingMoreGoesOut() throws Exception {
        table.add("a", "b", "c");
        var first = CompletableFuture.supplyAsync(relay::relayOnce);
        await(0, 3).errorNext(new RecordTooLargeException("too large"));
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.STUCK);
        assertThat(table.published).isEmpty();

        // From now on each row waits for the one before it.
        var second = CompletableFuture.supplyAsync(relay::relayOnce);
        var producer = await(1, 1);
        Thread.sleep(100);
        producer.errorNext(new RecordTooLargeException("too large"));

        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.STUCK);
        assertThat(producer.history()).hasSize(1);
        assertThat(table.published).isEmpty();
    }

    // A busy pool turns the mark away while the rows are already out.
    @Test
    void aMarkThatFailsIsTriedAgainAndNothingIsSentTwice() {
        acknowledgeAtOnce = true;
        table.add("a", "b", "c");
        table.failingMarks = 2;

        assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.RETRY);
        assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.RETRY);
        assertThat(table.published).isEmpty();
        assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.IDLE);

        assertThat(table.published).containsExactlyElementsOf(table.ids());
        assertThat(producers)
                .singleElement()
                .satisfies(producer -> assertThat(producer.history()).hasSize(3));
    }

    // The broker can fail every record of a batch for the fault of one, with an error that names none.
    @Test
    void afterAnyFailureRowsAreSentOneAtATimeUntilAPassSucceeds() throws Exception {
        table.add("a", "b", "c");
        var first = CompletableFuture.supplyAsync(relay::relayOnce);
        await(0, 3).errorNext(new KafkaException("part of a batch with an invalid record"));
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.RETRY);

        var second = CompletableFuture.supplyAsync(relay::relayOnce);
        var producer = await(1, 1);
        for (int sent = 1; sent <= 3; sent++) {
            await(1, sent);
            Thread.sleep(100);
            assertThat(producer.history()).hasSize(sent);
            producer.completeNext();
        }
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.PUBLISHED);

        // The pass succeeded: the rows of the next go together again.
        table.add("d", "e");
        var third = CompletableFuture.supplyAsync(relay::relayOnce);
        await(1, 5);
        producer.completeNext();
        producer.completeNext();
        assertThat(third.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.PUBLISHED);
    }

    @Test
    void aLeadLostInsideABatchStopsBeforeTheNextWait() throws Exception {
        table.add("a", "a", "a");
        var pass = CompletableFuture.supplyAsync(relay::relayOnce);
        var producer = await(0, 1);
        leading.set(false);
        producer.completeNext();

        assertThat(pass.get(10, TimeUnit.SECONDS)).isEqualTo(OutboxRelay.Pass.RETRY);
        assertThat(producer.history()).hasSize(1);
        assertThat(table.published).containsExactly(table.ids().getFirst());
    }

    @Test
    void aPassTakesAHundredRowsAndTheAgeIsZeroOnlyWhenNoneWaits() {
        acknowledgeAtOnce = true;
        for (int i = 0; i < 150; i++) {
            table.add("key-" + i);
        }

        assertThat(age()).as("before anything was read").isEmpty();
        relay.relayOnce();

        assertThat(table.published).hasSize(100);
        assertThat(age())
                .as("50 rows still wait")
                .hasValueSatisfying(age -> assertThat(age).isGreaterThanOrEqualTo(3_600));
        relay.relayOnce();
        relay.relayOnce();
        assertThat(age()).hasValue(0L);
    }

    @Test
    void theAgeIsNotReportedBeforeTheOutboxWasRead() throws Exception {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        table.beforeTake = () -> {
            reading.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        relay.start();
        try {
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(age()).as("leading, and the rows are not read yet").isEmpty();
        } finally {
            release.countDown();
            relay.close();
        }
    }

    @Test
    void anIdleRelayWaits200Milliseconds() {
        assertThat(OutboxRelay.IDLE_WAIT).isEqualTo(Duration.ofMillis(200));
    }

    @Test
    void theProducerKeepsTheOrderAndWaitsForAllCopies() {
        assertThat(RelayProducers.settings("broker:9092", "relay"))
                .containsEntry("acks", "all")
                .containsEntry("enable.idempotence", true)
                .containsEntry("max.in.flight.requests.per.connection", 5)
                .containsEntry("retries", Integer.MAX_VALUE)
                .containsEntry("linger.ms", 5)
                .containsEntry("max.request.size", 1_048_576);
    }

    private Optional<Long> age() {
        return metrics.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals("atlas_outbox_oldest_unpublished_age_seconds"))
                .flatMap(metric -> metric.getLongGaugeData().getPoints().stream())
                .map(LongPointData::getValue)
                .findFirst();
    }

    private MockProducer<String, byte[]> await(int producer, int sent) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (producers.size() <= producer || producers.get(producer).history().size() < sent) {
            assertThat(System.nanoTime()).as("%d records were sent", sent).isLessThan(deadline);
            Thread.sleep(10);
        }
        return producers.get(producer);
    }

    private static final class Table implements OutboxTable {

        private final List<OutboxRow> rows = new ArrayList<>();
        final List<UUID> published = new CopyOnWriteArrayList<>();
        int failingMarks;
        Runnable beforeTake = () -> {};

        void add(String... keys) {
            for (var key : keys) {
                rows.add(new OutboxRow(
                        UUID.randomUUID(),
                        rows.size() + 1,
                        key.getBytes(StandardCharsets.UTF_8),
                        null,
                        Instant.now().minusSeconds(3_600)));
            }
        }

        List<UUID> ids() {
            return rows.stream().map(OutboxRow::eventId).toList();
        }

        @Override
        public List<OutboxRow> take(int limit) {
            beforeTake.run();
            return rows.stream()
                    .filter(row -> !published.contains(row.eventId()))
                    .limit(limit)
                    .toList();
        }

        @Override
        public void markPublished(List<UUID> eventIds) {
            if (failingMarks > 0) {
                failingMarks--;
                throw new IllegalStateException("no connection in time");
            }
            published.addAll(eventIds);
        }
    }
}
