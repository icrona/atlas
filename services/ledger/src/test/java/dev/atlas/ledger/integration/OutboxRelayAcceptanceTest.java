package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.RelayUnderTest.header;
import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.ledger.adapter.out.kafka.EntryPostedEvents;
import dev.atlas.ledger.adapter.out.postgres.JooqPlatformUnitOfWork;
import dev.atlas.ledger.adapter.out.postgres.LedgerOutboxTable;
import dev.atlas.ledger.adapter.out.postgres.PostgresLeaderLocks;
import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.libs.outbox.OutboxRelay;
import dev.atlas.libs.outbox.OutboxRow;
import dev.atlas.libs.outbox.OutboxTable;
import dev.atlas.libs.outbox.RelayProducers;
import io.opentelemetry.api.trace.Span;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The relay of slice 3 on the ledger's own outbox, roles and leader locks, against a real broker. The service of the
 * harness has no Kafka address, so its relay is off and the test steps or starts its own.
 */
class OutboxRelayAcceptanceTest {

    private static KafkaContainer kafka;

    private PostingHarness harness;
    private HikariDataSource pool;
    private String seller;
    private UUID shop;

    @BeforeAll
    static void startBroker() {
        kafka = RelayUnderTest.startBroker();
    }

    @AfterAll
    static void stopBroker() {
        if (kafka != null) {
            kafka.stop();
        }
    }

    @BeforeEach
    void start() {
        harness = PostingHarness.start();
        // The relay's own pool, so that what it holds can be seen apart from everything else.
        var config = new HikariConfig();
        config.setJdbcUrl(LedgerUnderTest.url(harness.database));
        config.setUsername(LedgerUnderTest.PLATFORM);
        config.setPassword(LedgerUnderTest.PLATFORM_PASSWORD);
        config.setMaximumPoolSize(1);
        pool = new HikariDataSource(config);
        shop = UUID.randomUUID();
        seller = harness.open(shop, "SELLER_PENDING");
    }

    @AfterEach
    void stop() {
        pool.close();
        harness.close();
    }

    // Killed once the broker has acknowledged: a relay that marked without waiting fails the count at the mark.
    @Test
    void acceptance14_slice3_aRelayKilledAfterThePublishAndBeforeTheMarkPublishesTheSameEventsAgain() {
        post(20);
        var events = events();
        var acknowledged = new AtomicInteger();
        var acknowledgedAtTheMark = new CopyOnWriteArrayList<Integer>();
        var killed = new OutboxTable() {
            @Override
            public List<OutboxRow> take(int limit) {
                return table().take(limit);
            }

            @Override
            public void markPublished(List<UUID> eventIds) {
                acknowledgedAtTheMark.add(acknowledged.get());
                throw new IllegalStateException("killed after the acknowledgements, before the mark");
            }
        };
        // Closed without another pass: it never tries its mark again.
        try (var first = relay(killed, lead(() -> true), () -> counting(acknowledged), new TestTelemetry())) {
            assertThat(first.relayOnce()).isEqualTo(OutboxRelay.Pass.RETRY);
        }
        assertThat(acknowledgedAtTheMark).containsExactly(20);
        assertThat(unpublished()).isEqualTo(20);

        try (var second = relay(table())) {
            assertThat(second.relayOnce()).isEqualTo(OutboxRelay.Pass.PUBLISHED);
        }

        assertThat(unpublished()).isZero();
        var mine = mine();
        assertThat(mine).hasSize(40);
        // For each key: the same event twice, the repeat behind the first.
        events.forEach(event -> assertThat(mine.stream()
                        .filter(record -> record.key().equals(event.entry()))
                        .map(record -> header(record, OutboxRelay.EVENT_ID_HEADER)))
                .containsExactly(event.id(), event.id()));
        // And each partition has them in the order of the outbox, both times.
        for (int partition = 0; partition < 6; partition++) {
            int number = partition;
            var ids = mine.stream()
                    .filter(record -> record.partition() == number)
                    .map(record -> header(record, OutboxRelay.EVENT_ID_HEADER))
                    .toList();
            var inOrder = events.stream().map(Event::id).filter(ids::contains).toList();
            var twice = new ArrayList<>(inOrder);
            twice.addAll(inOrder);
            assertThat(ids).containsExactlyElementsOf(twice);
        }
    }

    @Test
    void slice3_aRowThatADeadRelayHadTakenIsTakenAgain() {
        post(3);
        // The relay that takes the rows dies before it sends.
        assertThat(table().take(100)).hasSize(3);
        assertThat(harness.count("SELECT count(*) FROM ledger.outbox WHERE taken_at IS NOT NULL"))
                .isEqualTo(3);

        try (var relay = relay(table())) {
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.PUBLISHED);
        }

        assertThat(mine()).hasSize(3);
        assertThat(unpublished()).isZero();
    }

    @Test
    void slice3_aRecordHasTheKeyTheHeadersAndTheStoredTrace() throws Exception {
        post(1);
        var current = new CopyOnWriteArrayList<String>();
        var connectionsHeld = new CopyOnWriteArrayList<Integer>();
        var takenWhenSent = new CopyOnWriteArrayList<Long>();
        var telemetry = new TestTelemetry();
        try (var relay = relay(
                table(),
                lead(() -> true),
                () -> observed(record -> {
                    current.add(Span.current().getSpanContext().getTraceId());
                    connectionsHeld.add(pool.getHikariPoolMXBean().getActiveConnections());
                    takenWhenSent.add(harness.count(
                            "SELECT count(*) FROM ledger.outbox WHERE taken_at IS NOT NULL AND published_at IS NULL"));
                }),
                telemetry)) {
            relay.relayOnce();
        }

        var event = events().getFirst();
        var record = mine().getFirst();
        assertThat(record.key()).isEqualTo(event.entry());
        assertThat(header(record, "atlas-event-id")).isEqualTo(event.id());
        assertThat(header(record, "atlas-event-type")).isEqualTo("EntryPosted");
        assertThat(header(record, "traceparent")).isEqualTo(PostingHarness.TRACEPARENT);
        assertThat(EntryPosted.parseFrom(record.value()).getEventId()).isEqualTo(event.id());
        // What the Java agent would write is the stored context.
        assertThat(current).containsExactly(PostingHarness.TRACEPARENT.split("-")[1]);
        assertThat(connectionsHeld).as("pooled connections held while sending").containsExactly(0);
        assertThat(takenWhenSent).as("taken_at committed before the send").containsExactly(1L);
    }

    @Test
    void slice3_everyEntryIsPublishedOnceWhilePostingGoesOn() throws Exception {
        try (var relay = relay(table());
                var clients = Executors.newFixedThreadPool(8)) {
            relay.start();
            var posts = new ArrayList<CompletableFuture<?>>();
            for (int i = 0; i < 300; i++) {
                var entry = payin(shop, seller, 1, PostingHarness.reference());
                posts.add(CompletableFuture.runAsync(() -> harness.entry(entry), clients));
            }
            CompletableFuture.allOf(posts.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
            await(() -> unpublished() == 0);
        }

        assertThat(mine())
                .extracting(record -> header(record, OutboxRelay.EVENT_ID_HEADER))
                .containsExactlyInAnyOrderElementsOf(
                        events().stream().map(Event::id).toList());
    }

    // The in-process half of acceptance test 20.
    @Test
    void slice3_onlyTheLeaderPublishesAndTheOtherTakesOverWhenItsSessionIsClosed() throws Exception {
        var firstSent = new CopyOnWriteArrayList<String>();
        var secondSent = new CopyOnWriteArrayList<String>();
        var firstTelemetry = new TestTelemetry();
        var secondTelemetry = new TestTelemetry();
        var cutOff = new AtomicBoolean();
        try (var firstLocks = locks("ledger:outbox-relay:first");
                var secondLocks = locks("ledger:outbox-relay:second")) {
            var firstLead = new Leadership(firstLocks);
            var secondLead = new Leadership(secondLocks);
            // Once it has lost its session, the first cannot ask again: it is as good as gone.
            try (var first = relay(
                            table(),
                            lead(() -> !cutOff.get() && firstLead.leads(Job.OUTBOX_RELAY)),
                            () -> observed(record -> firstSent.add(record.key())),
                            firstTelemetry);
                    var second = relay(
                            table(),
                            lead(() -> secondLead.leads(Job.OUTBOX_RELAY)),
                            () -> observed(record -> secondSent.add(record.key())),
                            secondTelemetry)) {
                first.start();
                await(() -> leaderSessions().equals(List.of("ledger:outbox-relay:first")));
                second.start();
                post(10);
                await(() -> unpublished() == 0);
                assertThat(firstSent).hasSize(10);
                assertThat(secondSent).isEmpty();

                cutOff.set(true);
                endSession("ledger:outbox-relay:first");
                post(10);
                await(() -> unpublished() == 0);

                assertThat(leaderSessions()).containsExactly("ledger:outbox-relay:second");
                assertThat(secondSent).hasSize(10);
                assertThat(firstSent).hasSize(10);
                assertThat(secondTelemetry.count("atlas_leader_lock_changes", "outbox-relay"))
                        .isZero();
            }
        }
        // Nothing was skipped.
        assertThat(mine())
                .extracting(record -> header(record, OutboxRelay.EVENT_ID_HEADER))
                .containsAll(events().stream().map(Event::id).toList());
    }

    @Test
    void slice3_aBrokerThatIsDownIsRetriedAndNothingIsMarked() throws Exception {
        post(3);
        var down = new AtomicBoolean(true);
        // A port where nothing listens, until the broker is "back".
        Supplier<Producer<String, byte[]>> producers =
                () -> RelayProducers.create(down.get() ? "localhost:1" : kafka.getBootstrapServers(), "test");
        try (var relay = relay(table(), lead(() -> true), producers, new TestTelemetry())) {
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.RETRY);
            assertThat(unpublished()).isEqualTo(3);

            relay.start();
            Thread.sleep(2_000);
            assertThat(unpublished()).isEqualTo(3);
            down.set(false);

            await(() -> unpublished() == 0);
        }
        assertThat(mine()).hasSize(3);
    }

    @Test
    void slice3_aRowThatCanNeverBeSentStopsTheRelayAndIsNotSkipped() throws Exception {
        post(3);
        var poison = events().get(1);
        // Above the broker's limit of about 1 MB, and still an event with its entry.
        var stored = EntryPosted.parseFrom(payload(poison.id()));
        var large = stored.toBuilder()
                .setEntry(stored.getEntry().toBuilder().setReason("x".repeat(1_500_000)))
                .build();
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement =
                        connection.prepareStatement("UPDATE ledger.outbox SET payload = ? WHERE event_id = ?")) {
            statement.setBytes(1, large.toByteArray());
            statement.setObject(2, UUID.fromString(poison.id()));
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }

        try (var errors = new RelayErrors();
                var relay = relay(table())) {
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.STUCK);
            assertThat(relay.relayOnce()).isEqualTo(OutboxRelay.Pass.STUCK);

            assertThat(errors.messages)
                    .hasSize(2)
                    .allSatisfy(message -> assertThat(message).contains(poison.id(), "can never be sent"));
        }

        assertThat(mine())
                .extracting(record -> header(record, OutboxRelay.EVENT_ID_HEADER))
                .containsExactly(events().getFirst().id());
        assertThat(unpublished()).isEqualTo(2);
    }

    private record Event(String id, String entry) {}

    /** In the order of the outbox. */
    private List<Event> events() {
        var events = new ArrayList<Event>();
        try (var connection = harness.connect(LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD);
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT payload FROM ledger.outbox ORDER BY seq")) {
            while (result.next()) {
                var event = EntryPosted.parseFrom(result.getBytes(1));
                events.add(new Event(event.getEventId(), event.getEntry().getId()));
            }
        } catch (SQLException | com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
        return events;
    }

    private byte[] payload(String event) throws SQLException {
        try (var connection = harness.connect(LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD);
                var statement = connection.prepareStatement("SELECT payload FROM ledger.outbox WHERE event_id = ?")) {
            statement.setObject(1, UUID.fromString(event));
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getBytes(1);
            }
        }
    }

    /** The records of this test's events: the topic also holds those of the tests before. */
    private List<ConsumerRecord<String, byte[]>> mine() {
        var ids = events().stream().map(Event::id).toList();
        return RelayUnderTest.published(kafka).stream()
                .filter(record -> ids.contains(header(record, OutboxRelay.EVENT_ID_HEADER)))
                .toList();
    }

    private void post(int entries) {
        for (int i = 0; i < entries; i++) {
            harness.entry(payin(shop, seller, 1, PostingHarness.reference()));
        }
    }

    private long unpublished() {
        return harness.count("SELECT count(*) FROM ledger.outbox WHERE published_at IS NULL");
    }

    private OutboxTable table() {
        return new LedgerOutboxTable(
                new JooqPlatformUnitOfWork(DSL.using(pool, SQLDialect.POSTGRES), 1, Duration.ofSeconds(30)));
    }

    private OutboxRelay relay(OutboxTable table) {
        return relay(
                table,
                lead(() -> true),
                () -> RelayProducers.create(kafka.getBootstrapServers(), "test"),
                new TestTelemetry());
    }

    private static OutboxRelay relay(
            OutboxTable table,
            OutboxRelay.Lead lead,
            Supplier<Producer<String, byte[]>> producers,
            TestTelemetry telemetry) {
        return new OutboxRelay(
                new OutboxRelay.Settings(EntryPostedEvents.TOPIC, Duration.ofMillis(100), "test-relay"),
                table,
                EntryPostedEvents::envelope,
                producers,
                lead,
                telemetry.sdk.getMeter("test"));
    }

    private static OutboxRelay.Lead lead(BooleanSupplier leads) {
        return new OutboxRelay.Lead(leads, () -> {}, () -> {});
    }

    /** A producer that tells the test about each record before it sends it. */
    private static Producer<String, byte[]> observed(
            java.util.function.Consumer<ProducerRecord<String, byte[]>> before) {
        var settings = Map.<String, Object>of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                kafka.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG,
                "all");
        return new KafkaProducer<>(settings, new StringSerializer(), new ByteArraySerializer()) {
            @Override
            public Future<RecordMetadata> send(ProducerRecord<String, byte[]> record) {
                before.accept(record);
                return super.send(record);
            }
        };
    }

    /** A producer whose send is done only once somebody has waited for it, and which counts those. */
    private static Producer<String, byte[]> counting(AtomicInteger acknowledged) {
        var settings = Map.<String, Object>of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                kafka.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG,
                "all");
        return new KafkaProducer<>(settings, new StringSerializer(), new ByteArraySerializer()) {
            @Override
            public Future<RecordMetadata> send(ProducerRecord<String, byte[]> record) {
                var sent = super.send(record);
                return new FutureTask<>(sent::get) {
                    @Override
                    public RecordMetadata get() throws InterruptedException, ExecutionException {
                        run();
                        var metadata = super.get();
                        acknowledged.incrementAndGet();
                        return metadata;
                    }
                };
            }
        };
    }

    // A take that waits for the mark of another session must not hand out what that mark published.
    @Test
    void slice3_aTakeThatWaitsForAMarkDoesNotReturnThePublishedRows() throws Exception {
        post(3);
        try (var other = harness.connect(LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
                var statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.executeUpdate("UPDATE ledger.outbox SET published_at = clock_timestamp()");
            var taken = CompletableFuture.supplyAsync(() -> table().take(100));
            harness.awaitALockWait();
            other.commit();

            assertThat(taken.get(30, TimeUnit.SECONDS)).isEmpty();
        }
    }

    private PostgresLeaderLocks locks(String name) {
        return new PostgresLeaderLocks(
                LedgerUnderTest.url(harness.database),
                LedgerUnderTest.PLATFORM,
                LedgerUnderTest.PLATFORM_PASSWORD,
                name);
    }

    /** The sessions that hold the lock of job number 3, by their names. */
    private List<String> leaderSessions() {
        var names = new ArrayList<String>();
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT a.application_name FROM pg_locks l"
                        + " JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'advisory'"
                        + " AND l.classid = " + PostgresLeaderLocks.LOCK_CLASS + " AND l.objid = 3")) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return names;
    }

    private void endSession(String name) throws SQLException {
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE application_name = ?")) {
            statement.setString(1, name);
            statement.execute();
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("it happened in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    /** The ERROR lines of the relay, as they reach {@code java.util.logging}. */
    private static final class RelayErrors implements AutoCloseable {

        private static final Logger RELAY = Logger.getLogger(OutboxRelay.class.getName());

        final List<String> messages = new CopyOnWriteArrayList<>();

        private final Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
                    messages.add(record.getMessage());
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        RelayErrors() {
            RELAY.addHandler(handler);
        }

        @Override
        public void close() {
            RELAY.removeHandler(handler);
        }
    }
}
