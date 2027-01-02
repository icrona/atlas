package dev.atlas.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.OpenTelemetry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** The relay against a real broker, with many events for each key, which the ledger does not have. */
class OutboxRelayKafkaTest {

    private static KafkaContainer kafka;

    @BeforeAll
    static void start() {
        kafka = new KafkaContainer(DockerImageName.parse(System.getProperty("atlas.kafka.image"))
                        .asCompatibleSubstituteFor("apache/kafka"))
                .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
                // A broker takes long to start on a busy machine.
                .withStartupTimeout(Duration.ofMinutes(5));
        kafka.start();
    }

    @AfterAll
    static void stop() {
        if (kafka != null) {
            kafka.stop();
        }
    }

    // Rows are added while the relay runs, as commits arrive.
    @Test
    void theEventsOfOneKeyArriveInOrderUnderLoad() throws Exception {
        var topic = create(Map.of());
        var table = new Table();
        try (var relay = relay(topic, table)) {
            relay.start();
            for (int i = 0; i < 2_000; i++) {
                table.add("key-" + i % 7, Integer.toString(i));
                if (i % 200 == 0) {
                    Thread.sleep(20);
                }
            }
            table.awaitPublished(2_000);
        }

        var byKey = new HashMap<String, List<Integer>>();
        for (var record : read(topic, 2_000)) {
            byKey.computeIfAbsent(record.key(), key -> new ArrayList<>())
                    .add(Integer.parseInt(new String(record.value(), StandardCharsets.UTF_8)));
        }
        assertThat(byKey)
                .hasSize(7)
                .allSatisfy((key, values) -> assertThat(values).isSorted());
        assertThat(byKey.values().stream().mapToInt(List::size).sum()).isEqualTo(2_000);
    }

    // The topic takes less than the producer lets through, so only the broker can refuse the record.
    @Test
    void aRecordThatTheBrokerRefusesForGoodStopsTheRelayThere() throws Exception {
        var topic = create(Map.of("max.message.bytes", "2000"));
        var table = new Table();
        table.add("a", "first");
        table.add("b", "x".repeat(10_000));
        table.add("c", "third");
        try (var relay = relay(topic, table)) {
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.STUCK);
            var sentOnTheFirstPass = read(topic, 1).size();
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.STUCK);

            assertThat(table.published()).isEqualTo(1);
            // The first pass may have had the row behind it on the way; no later pass sends it again.
            assertThat(read(topic, sentOnTheFirstPass)).hasSize(sentOnTheFirstPass);
        }
    }

    // Both records go to one partition in one pass. The producer splits a batch that is too large by itself, so this
    // pins the outcome against a real broker; the unit tests pin the switch to one row at a time.
    @Test
    void aRecordTooLargeForTheTopicBehindANormalOneIsFoundAndStopsTheRelay() throws Exception {
        var topic = create(1, Map.of("max.message.bytes", "2000"));
        var table = new Table();
        table.add("a", "first");
        table.add("b", "x".repeat(10_000));
        try (var relay = relay(topic, table)) {
            var pass = relay.relayOnce();
            for (int i = 0; i < 3 && pass != OutboxRelay.Pass.STUCK; i++) {
                pass = relay.relayOnce();
            }

            assertThat(pass).isEqualTo(OutboxRelay.Pass.STUCK);
            assertThat(table.published()).isEqualTo(1);
        }
    }

    private static OutboxRelay relay(String topic, Table table) {
        return new OutboxRelay(
                new OutboxRelay.Settings(topic, Duration.ofMillis(100), "relay"),
                table,
                row -> new EventEnvelope(table.key(row), "Happened"),
                () -> RelayProducers.create(kafka.getBootstrapServers(), "test"),
                new OutboxRelay.Lead(() -> true, () -> {}, () -> {}),
                OpenTelemetry.noop().getMeter("test"));
    }

    private static String create(Map<String, String> settings) throws InterruptedException, ExecutionException {
        return create(6, settings);
    }

    private static String create(int partitions, Map<String, String> settings)
            throws InterruptedException, ExecutionException {
        var topic = "topic-" + UUID.randomUUID();
        try (var admin =
                Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1).configs(settings)))
                    .all()
                    .get();
        }
        return topic;
    }

    /** At least {@code count} records, and whatever else has arrived by then. */
    private static List<ConsumerRecord<String, byte[]>> read(String topic, int count) {
        var records = new ArrayList<ConsumerRecord<String, byte[]>>();
        try (var consumer = new KafkaConsumer<>(
                Map.<String, Object>of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        kafka.getBootstrapServers(),
                        ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                        "earliest"),
                new StringDeserializer(),
                new ByteArrayDeserializer())) {
            var partitions = consumer.partitionsFor(topic).stream()
                    .map(partition -> new TopicPartition(topic, partition.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            int quiet = 0;
            while (records.size() < count || quiet < 3) {
                assertThat(System.nanoTime()).as("%d records arrived", count).isLessThan(deadline);
                var polled = consumer.poll(Duration.ofMillis(300));
                polled.forEach(records::add);
                quiet = polled.isEmpty() ? quiet + 1 : 0;
            }
        }
        return records;
    }

    private static final class Table implements OutboxTable {

        private final List<OutboxRow> rows = new ArrayList<>();
        private final Map<UUID, String> keys = new HashMap<>();
        private int published;

        synchronized void add(String key, String value) {
            var id = UUID.randomUUID();
            keys.put(id, key);
            rows.add(new OutboxRow(id, rows.size(), value.getBytes(StandardCharsets.UTF_8), null, Instant.now()));
        }

        synchronized String key(OutboxRow row) {
            return keys.get(row.eventId());
        }

        synchronized int published() {
            return published;
        }

        // Rows are marked from the front, as the relay marks them.
        @Override
        public synchronized List<OutboxRow> take(int limit) {
            return List.copyOf(rows.subList(published, Math.min(rows.size(), published + limit)));
        }

        @Override
        public synchronized void markPublished(List<UUID> eventIds) {
            published += eventIds.size();
        }

        void awaitPublished(int count) throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (published() < count) {
                assertThat(System.nanoTime())
                        .as("%d rows were published", count)
                        .isLessThan(deadline);
                Thread.sleep(50);
            }
        }
    }
}
