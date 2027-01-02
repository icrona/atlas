package dev.atlas.payments.integration;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.libs.outbox.OutboxRelay;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** The shared relay on the outbox of payments. The events themselves arrive with slice 5. */
class RelayWiringTest {

    private static final String TOPIC = "payments.events.v1";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    void slice4_withNoKafkaAddressTheRelayIsOff() {
        try (var harness = PaymentsHarness.start()) {
            assertThat(harness.payments.getBeansOfType(OutboxRelay.class)).isEmpty();
        }
    }

    @Test
    void slice4_aRowOfTheOutboxIsPublishedWithItsKeyAndNameAndMarked() throws Exception {
        var image = DockerImageName.parse(System.getProperty("atlas.kafka.image"))
                .asCompatibleSubstituteFor("apache/kafka");
        try (var kafka = new KafkaContainer(image)) {
            kafka.start();
            try (var admin = Admin.create(Map.<String, Object>of("bootstrap.servers", kafka.getBootstrapServers()))) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1)))
                        .all()
                        .get(60, TimeUnit.SECONDS);
            }
            try (var harness = PaymentsHarness.start(List.of(
                    "--PAYMENTS_KAFKA_BOOTSTRAP_SERVERS=" + kafka.getBootstrapServers(),
                    "--PAYMENTS_LEADER_RETRY_INTERVAL=100ms"))) {
                var id = UUID.randomUUID();
                insert(harness, id);

                var record = published(kafka).getFirst();

                assertThat(record.key()).isEqualTo("the-key");
                assertThat(header(record, "atlas-event-id")).isEqualTo(id.toString());
                assertThat(header(record, "atlas-event-type")).isEqualTo("PaymentCreated");
                // The trace that wrote the row goes on to the consumers.
                assertThat(header(record, "traceparent")).isEqualTo(TRACEPARENT);
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (harness.query("SELECT published_at FROM payments.outbox") == null) {
                    assertThat(System.nanoTime()).as("the row was marked").isLessThan(deadline);
                    Thread.sleep(50);
                }
                // Job number 1 of payments, on a session that names the job and the instance.
                assertThat(harness.query("SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a USING (pid)"
                                + " WHERE l.locktype = 'advisory' AND l.classid = " + 0x41544C53
                                + " AND l.objid = 1 AND a.application_name LIKE 'payments:outbox-relay:_%'"))
                        .isEqualTo("1");
            }
        }
    }

    private static void insert(PaymentsHarness harness, UUID id) throws SQLException {
        try (var connection = harness.connect(PaymentsUnderTest.PLATFORM, PaymentsUnderTest.PLATFORM_PASSWORD);
                var statement = connection.createStatement()) {
            statement.execute("INSERT INTO payments.outbox (event_id, event_type, event_key, aggregate_version,"
                    + " payload, trace_context) VALUES ('" + id + "', 'PaymentCreated', 'the-key', 1, '\\x01', '"
                    + TRACEPARENT + "')");
        }
    }

    private static List<ConsumerRecord<String, byte[]>> published(KafkaContainer kafka) {
        var partition = new TopicPartition(TOPIC, 0);
        try (var consumer = new KafkaConsumer<>(
                Map.<String, Object>of("bootstrap.servers", kafka.getBootstrapServers()),
                new StringDeserializer(),
                new ByteArrayDeserializer())) {
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            var records = new ArrayList<ConsumerRecord<String, byte[]>>();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (records.isEmpty()) {
                assertThat(System.nanoTime()).as("a record arrived").isLessThan(deadline);
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            return records;
        }
    }

    private static String header(ConsumerRecord<String, byte[]> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }
}
