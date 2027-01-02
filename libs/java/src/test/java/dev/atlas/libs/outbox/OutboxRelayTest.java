package dev.atlas.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.OpenTelemetry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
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
    private final OutboxRelay relay = new OutboxRelay(
            new OutboxRelay.Settings("topic", Duration.ofSeconds(5), "relay"),
            table,
            row -> new EventEnvelope(new String(row.payload(), StandardCharsets.UTF_8), "Happened"),
            () -> {
                var producer = new MockProducer<>(false, null, new StringSerializer(), new ByteArraySerializer());
                producers.add(producer);
                return producer;
            },
            new OutboxRelay.Lead(() -> true, () -> {}, () -> {}),
            OpenTelemetry.noop().getMeter("test"));

    @Test
    void theSecondEventOfAKeyIsSentOnlyWhenTheFirstIsAcknowledged() throws Exception {
        table.add("a", "b", "a");
        var pass = CompletableFuture.supplyAsync(relay::relayOnce);

        var producer = await(0, 2);
        Thread.sleep(100);
        assertThat(producer.history()).extracting(ProducerRecord::key).containsExactly("a", "b");
        producer.completeNext();
        producer.completeNext();
        await(0, 3);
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
        final List<UUID> published = new ArrayList<>();

        void add(String... keys) {
            for (var key : keys) {
                rows.add(new OutboxRow(
                        UUID.randomUUID(), rows.size() + 1, key.getBytes(StandardCharsets.UTF_8), null, Instant.now()));
            }
        }

        List<UUID> ids() {
            return rows.stream().map(OutboxRow::eventId).toList();
        }

        @Override
        public List<OutboxRow> take(int limit) {
            return rows.stream()
                    .filter(row -> !published.contains(row.eventId()))
                    .limit(limit)
                    .toList();
        }

        @Override
        public void markPublished(List<UUID> eventIds) {
            published.addAll(eventIds);
        }
    }
}
