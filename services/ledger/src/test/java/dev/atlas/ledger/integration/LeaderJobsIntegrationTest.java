package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.adapter.in.scheduler.JobMetrics;
import dev.atlas.ledger.adapter.in.scheduler.LeaderJob;
import dev.atlas.ledger.adapter.in.scheduler.PartitionUpkeep;
import dev.atlas.ledger.adapter.in.scheduler.TrialBalanceCheck;
import dev.atlas.ledger.adapter.out.postgres.JooqPlatformUnitOfWork;
import dev.atlas.ledger.adapter.out.postgres.PostgresLeaderLocks;
import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.JournalPartitionsService;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.TrialBalanceService;
import dev.atlas.ledger.application.port.out.LeaderLocks;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The jobs ticked by hand, each instance with its own session for the locks. */
class LeaderJobsIntegrationTest {

    private static final YearMonth THIS_MONTH = YearMonth.now(ZoneOffset.UTC);
    // Every tick is due.
    private static final Duration ALWAYS = Duration.ofNanos(1);

    private static PostgreSQLContainer database;

    @BeforeAll
    static void start() {
        database = LedgerUnderTest.startDatabase();
        LedgerUnderTest.migrate(database);
    }

    @AfterAll
    static void stop() {
        if (database != null) {
            database.stop();
        }
    }

    @Test
    void twoInstancesRunEachJobOncePerTick() {
        try (var first = locks();
                var second = locks()) {
            for (var job : Job.values()) {
                var runs = new AtomicInteger();
                var otherRuns = new AtomicInteger();
                var one = job(job, first, runs::incrementAndGet, new TestTelemetry());
                var two = job(job, second, otherRuns::incrementAndGet, new TestTelemetry());

                for (int tick = 1; tick <= 5; tick++) {
                    CompletableFuture.allOf(
                                    CompletableFuture.runAsync(one::tick), CompletableFuture.runAsync(two::tick))
                            .join();

                    assertThat(runs.get() + otherRuns.get())
                            .as("%s after tick %d", job, tick)
                            .isEqualTo(tick);
                }
                // Whoever won the first tick keeps the job.
                assertThat(List.of(runs.get(), otherRuns.get())).containsExactlyInAnyOrder(5, 0);
            }
        }
    }

    @Test
    void aJobWhoseLeaderLosesItsSessionPassesToTheOtherInstance() throws SQLException {
        try (var first = locks();
                var second = locks()) {
            var runs = new AtomicInteger();
            var otherRuns = new AtomicInteger();
            var telemetry = new TestTelemetry();
            var one = job(Job.TRIAL_BALANCE, first, runs::incrementAndGet, telemetry);
            var two = job(Job.TRIAL_BALANCE, second, otherRuns::incrementAndGet, new TestTelemetry());
            one.tick();
            two.tick();

            asSuperuser("SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity"
                    + " WHERE application_name = 'ledger-leader-locks'"
                    + " AND pid IN (SELECT pid FROM pg_locks WHERE locktype = 'advisory')");

            // The first finds its session gone and holds nothing; the second is next to ask.
            one.tick();
            two.tick();
            one.tick();

            assertThat(runs.get()).isEqualTo(1);
            assertThat(otherRuns.get()).isEqualTo(1);
            assertThat(telemetry.count("atlas_leader_lock_changes", "trial-balance"))
                    .isEqualTo(2);
        }
    }

    @Test
    void theLockOfAJobIsNoneOfTheSingleKeyLocks() throws SQLException {
        try (var locks = locks()) {
            assertThat(locks.tryHold(Job.TRIAL_BALANCE)).isTrue();

            // objsubid is 2 for a pair of keys and 1 for a single key, such as the lock on an idempotency key.
            try (var connection = superuser();
                    var statement = connection.createStatement();
                    var result = statement.executeQuery(
                            "SELECT classid, objid, objsubid FROM pg_locks" + " WHERE locktype = 'advisory'")) {
                assertThat(result.next()).isTrue();
                assertThat(List.of(result.getInt(1), result.getInt(2), result.getInt(3)))
                        .containsExactly(PostgresLeaderLocks.LOCK_CLASS, 1, 2);
            }
        }
    }

    @Test
    void theJobsFailCleanlyWhileTheDatabaseIsDownAndRunAgainAfterwards() throws SQLException {
        var telemetry = new TestTelemetry();
        var metrics = metrics(telemetry);
        var check = new TrialBalanceCheck(new TrialBalanceService(units()), metrics, Clock.systemUTC());
        try (var errors = new CapturedErrors();
                var locks = locks()) {
            // One job asks the database who leads. The other is sure that it leads, as between two ticks.
            var asking =
                    new LeaderJob(Job.TRIAL_BALANCE, ALWAYS, ALWAYS, ALWAYS, new Leadership(locks), check, metrics);
            var leading = job(Job.JOURNAL_PARTITIONS, always(), upkeep(metrics, 2), telemetry, metrics);
            asking.tick();
            leading.tick();
            assertThat(telemetry.gauge("atlas_trial_balance_difference_minor")).isNotEmpty();

            asSuperuser(
                    "ALTER ROLE ledger_platform NOLOGIN",
                    "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity WHERE usename = 'ledger_platform'");
            try {
                asking.tick();
                asking.tick();
                leading.tick();

                assertThat(telemetry.gauge("atlas_trial_balance_difference_minor"))
                        .isEmpty();
                assertThat(telemetry.count("atlas_scheduled_job_failures", "journal-partitions"))
                        .isEqualTo(1);
                assertThat(errors.messages).singleElement().asString().contains("journal-partitions");
            } finally {
                asSuperuser("ALTER ROLE ledger_platform LOGIN");
            }

            asking.tick();
            leading.tick();

            assertThat(telemetry.gauge("atlas_trial_balance_difference_minor")).containsKey("SGD");
            assertThat(telemetry.count("atlas_scheduled_job_failures", "journal-partitions"))
                    .isEqualTo(1);
        }
    }

    @Test
    void aRunThatFindsNoConnectionIsSkippedAndCounted() throws Exception {
        var telemetry = new TestTelemetry();
        var metrics = metrics(telemetry);
        var units = new JooqPlatformUnitOfWork(dsl(), 1, Duration.ofMillis(250));
        var check = new TrialBalanceCheck(new TrialBalanceService(units), metrics, Clock.systemUTC());
        var taken = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var posting = CompletableFuture.runAsync(() -> units.execute(session -> {
            taken.countDown();
            await(release);
            return null;
        }));
        try {
            await(taken);

            job(Job.TRIAL_BALANCE, always(), check, telemetry, metrics).tick();

            assertThat(telemetry.count("atlas_scheduled_job_skipped_runs", "trial-balance"))
                    .isEqualTo(1);
            assertThat(telemetry.count("atlas_scheduled_job_failures", "trial-balance"))
                    .isZero();
        } finally {
            release.countDown();
        }
        posting.get(30, TimeUnit.SECONDS);
    }

    @Test
    void thePartitionJobMakesTheMissingMonthsAndASecondRunChangesNothing() throws SQLException {
        var telemetry = new TestTelemetry();
        var metrics = metrics(telemetry);
        var service = new JournalPartitionsService(units(), 2);
        // The current month too, as if nothing had made a partition for a long while.
        for (int ahead = 0; ahead <= 2; ahead++) {
            drop(THIS_MONTH.plusMonths(ahead));
        }
        assertThat(service.monthsAhead()).isEqualTo(-1);
        var job = job(Job.JOURNAL_PARTITIONS, always(), new PartitionUpkeep(service, metrics), telemetry, metrics);

        job.tick();

        assertThat(partitionMonths()).contains(THIS_MONTH, THIS_MONTH.plusMonths(1), THIS_MONTH.plusMonths(2));
        assertThat(telemetry.gauge("atlas_journal_partition_months_ahead").get(""))
                .isEqualTo(2);
        var before = partitions();

        job.tick();

        assertThat(partitions()).isEqualTo(before);
        assertThat(telemetry.count("atlas_scheduled_job_failures", "journal-partitions"))
                .isZero();
    }

    @Test
    void thePartitionsMeetAcrossAYearBoundary() throws SQLException {
        // Twelve months after the current one always take in a December and the January after it.
        var service = new JournalPartitionsService(units(), 12);
        var december = YearMonth.of(THIS_MONTH.getYear(), 12);
        var january = december.plusMonths(1);
        try {
            service.createMissing();

            assertThat(service.monthsAhead()).isEqualTo(12);
            assertThat(partitionMonths()).contains(december, january);
            for (var table : List.of("journal_entries", "postings")) {
                assertThat(bound(table, december, 2)).isEqualTo(bound(table, january, 1));
            }
            var before = partitions();
            service.createMissing();
            assertThat(partitions()).isEqualTo(before);
        } finally {
            for (int ahead = 3; ahead <= 12; ahead++) {
                drop(THIS_MONTH.plusMonths(ahead));
            }
        }
    }

    // A posting that has written a balance holds ROW EXCLUSIVE on accounts until it commits.
    @Test
    void thePartitionJobGivesWayToAPostingAndMakesTheMonthLater() throws SQLException {
        var month = THIS_MONTH.plusMonths(3);
        try (var posting =
                        LedgerUnderTest.connect(database, LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
                var statement = posting.createStatement();
                // One connection for the job, so that the time measured is not that of opening connections.
                var jobs = LedgerUnderTest.connect(
                        database, LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD)) {
            var service = new JournalPartitionsService(
                    new JooqPlatformUnitOfWork(DSL.using(jobs, SQLDialect.POSTGRES), 1, Duration.ofSeconds(5)), 3);
            // Far longer than the job may wait, so that only a wait of the job's own choosing ends in time, however
            // slow the machine is.
            try (var settings = jobs.createStatement()) {
                settings.execute("SET lock_timeout = '60s'");
                settings.execute("SET statement_timeout = 0");
            }
            posting.setAutoCommit(false);
            statement.execute("UPDATE ledger.accounts SET version = version WHERE type = 'SUSPENSE'");
            var started = System.nanoTime();

            assertThatThrownBy(service::createMissing).isInstanceOf(LedgerBusyException.class);

            // Long before the minute this session would otherwise wait, and with nothing made.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(30));
            assertThat(partitionMonths()).doesNotContain(month);
            // A run with nothing to make takes no lock, so it does not mind the posting.
            new JournalPartitionsService(units(), 2).createMissing();
            posting.commit();

            service.createMissing();

            assertThat(partitionMonths()).contains(month);
        } finally {
            if (partitionMonths().contains(month)) {
                drop(month);
            }
        }
    }

    private static PartitionUpkeep upkeep(JobMetrics metrics, int ahead) {
        return new PartitionUpkeep(new JournalPartitionsService(units(), ahead), metrics);
    }

    private static PostgresLeaderLocks locks() {
        return new PostgresLeaderLocks(
                LedgerUnderTest.url(database), LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
    }

    private static LeaderLocks always() {
        return new LeaderLocks() {
            @Override
            public boolean tryHold(Job job) {
                return true;
            }

            @Override
            public void releaseAll() {}
        };
    }

    private static LeaderJob job(Job job, LeaderLocks locks, LeaderJob.Work work, TestTelemetry telemetry) {
        return job(job, locks, work, telemetry, metrics(telemetry));
    }

    private static LeaderJob job(
            Job job, LeaderLocks locks, LeaderJob.Work work, TestTelemetry telemetry, JobMetrics metrics) {
        return new LeaderJob(job, ALWAYS, ALWAYS, ALWAYS, new Leadership(locks), work, metrics);
    }

    private static JobMetrics metrics(TestTelemetry telemetry) {
        return new JobMetrics(telemetry.sdk.getMeter("test"));
    }

    // A new connection for each transaction, so that none is left over from before the database was down.
    private static org.jooq.DSLContext dsl() {
        var source = new PGSimpleDataSource();
        source.setUrl(LedgerUnderTest.url(database));
        source.setUser(LedgerUnderTest.PLATFORM);
        source.setPassword(LedgerUnderTest.PLATFORM_PASSWORD);
        return DSL.using(source, SQLDialect.POSTGRES);
    }

    private static PlatformUnitOfWork units() {
        return new JooqPlatformUnitOfWork(dsl(), 4, Duration.ofSeconds(5));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static java.sql.Connection superuser() throws SQLException {
        return LedgerUnderTest.connect(database, database.getUsername(), database.getPassword());
    }

    private static void asSuperuser(String... statements) throws SQLException {
        try (var connection = superuser();
                var statement = connection.createStatement()) {
            for (var sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String name(String table, YearMonth month) {
        return String.format(Locale.ROOT, "%s_y%04dm%02d", table, month.getYear(), month.getMonthValue());
    }

    private static void drop(YearMonth month) throws SQLException {
        for (var table : List.of("postings", "journal_entries")) {
            asSuperuser(
                    "ALTER TABLE ledger." + table + " DETACH PARTITION ledger." + name(table, month),
                    "DROP TABLE ledger." + name(table, month) + " CASCADE");
        }
    }

    /** Every partition with its identity and its bounds: a table that was made again would have another identity. */
    private static List<String> partitions() throws SQLException {
        var partitions = new ArrayList<String>();
        try (var connection = superuser();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT c.relname || ' ' || c.oid || ' '"
                        + " || pg_get_expr(c.relpartbound, c.oid) FROM pg_inherits i"
                        + " JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_class p ON p.oid = i.inhparent"
                        + " WHERE p.relname IN ('journal_entries', 'postings') AND c.relkind = 'r' ORDER BY 1")) {
            while (result.next()) {
                partitions.add(result.getString(1));
            }
        }
        return partitions;
    }

    /** The months that both journal tables have. */
    private static List<YearMonth> partitionMonths() throws SQLException {
        var names = partitions().stream()
                .map(row -> row.substring(0, row.indexOf(' ')))
                .toList();
        var months = new ArrayList<YearMonth>();
        for (int ahead = 0; ahead <= 12; ahead++) {
            var month = THIS_MONTH.plusMonths(ahead);
            if (names.contains(name("journal_entries", month)) && names.contains(name("postings", month))) {
                months.add(month);
            }
        }
        return months;
    }

    /** The first or the second bound of a partition, as the database writes it. */
    private static String bound(String table, YearMonth month, int which) throws SQLException {
        var row = partitions().stream()
                .filter(partition -> partition.startsWith(name(table, month) + " "))
                .findFirst()
                .orElseThrow();
        return row.split("'")[which * 2 - 1];
    }
}
