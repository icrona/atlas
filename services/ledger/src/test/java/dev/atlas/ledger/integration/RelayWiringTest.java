package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.RelayUnderTest.header;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.libs.outbox.OutboxRelay;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The relay as the service wires it: on with a Kafka address, off without one. */
class RelayWiringTest {

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void slice3_withNoKafkaAddressTheLedgerStartsAndTheRelayIsOff(String address) {
        try (var harness = PostingHarness.startWith("--LEDGER_KAFKA_BOOTSTRAP_SERVERS=" + address)) {
            post(harness);

            assertThat(harness.ledger.getBeansOfType(OutboxRelay.class)).isEmpty();
            assertThat(harness.count("SELECT count(*) FROM ledger.outbox WHERE taken_at IS NOT NULL"))
                    .isZero();
        }
    }

    @Test
    void slice3_withAKafkaAddressTheLedgerPublishesItsEntries() throws Exception {
        var telemetry = new TestTelemetry();
        try (var kafka = RelayUnderTest.startBroker();
                var harness = PostingHarness.start(
                        List.of(
                                "--LEDGER_KAFKA_BOOTSTRAP_SERVERS=" + kafka.getBootstrapServers(),
                                "--LEDGER_LEADER_RETRY_INTERVAL=100ms"),
                        telemetry.bean())) {
            var entry = post(harness);

            await(() -> harness.count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL") == 0);

            var record = RelayUnderTest.published(kafka).getFirst();
            assertThat(record.key()).isEqualTo(entry);
            assertThat(header(record, "atlas-event-type")).isEqualTo("EntryPosted");
            assertThat(header(record, "traceparent")).isEqualTo(PostingHarness.TRACEPARENT);
            assertThat(telemetry.count("atlas_leader_lock_changes", "outbox-relay"))
                    .isEqualTo(1);
            assertThat(telemetry.gauge("atlas_outbox_oldest_unpublished_age_seconds"))
                    .containsEntry("", 0L);
            // The session of the relay's lead says which job and which instance it is.
            try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                    var statement = connection.createStatement();
                    var result = statement.executeQuery("SELECT count(*) FROM pg_stat_activity"
                            + " WHERE application_name LIKE 'ledger:outbox-relay:_%'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(1);
            }
            // So does the session of the scheduled jobs.
            assertThat(harness.count("SELECT count(*) FROM pg_stat_activity"
                            + " WHERE application_name LIKE 'ledger:trial-balance,journal-partitions:_%'"))
                    .isEqualTo(1);
        }
    }

    /** One entry; its id. */
    private static String post(PostingHarness harness) {
        var shop = UUID.randomUUID();
        var seller = harness.open(shop, "SELLER_PENDING");
        return harness.entry(payin(shop, seller, 5, PostingHarness.reference())).getId();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("it happened in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
