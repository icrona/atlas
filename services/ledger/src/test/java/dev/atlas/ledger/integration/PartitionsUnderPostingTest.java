package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.ledger.application.JournalPartitionsService;
import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.port.out.JournalPartitions;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** The partition job makes months while entries are posted. Posting must not notice more than a short wait. */
class PartitionsUnderPostingTest {

    private static final int POSTERS = 8;
    private static final int ROUNDS = 8;
    private static final YearMonth THIS_MONTH = YearMonth.now(ZoneOffset.UTC);

    @Test
    void theJobMakesMonthsWhileEntriesArePostedWithoutADeadlock() throws Exception {
        try (var harness = PostingHarness.start();
                var threads = Executors.newFixedThreadPool(POSTERS)) {
            var shop = UUID.randomUUID();
            var sellers = new ArrayList<String>();
            for (int i = 0; i < 4; i++) {
                sellers.add(harness.open(shop, "SELLER_PENDING"));
            }
            var units = harness.ledger.getBean(PlatformUnitOfWork.class);
            var creations = new CopyOnWriteArrayList<Long>();
            var service = new JournalPartitionsService(timingCreations(units, creations), 12);
            var deadlocksBefore = deadlocks(harness);
            var loggedBefore = deadlocksLogged(harness);

            var stop = new AtomicBoolean();
            // Held to drop months, which does disturb posting and is the test's doing, not the job's.
            var quiet = new ReentrantReadWriteLock(true);
            var posted = new AtomicLong();
            var retried = new AtomicInteger();
            var longest = new AtomicLong();
            var posters = new ArrayList<Future<?>>();
            for (int i = 0; i < POSTERS; i++) {
                var seller = sellers.get(i % sellers.size());
                var bank = i % 2 == 0;
                posters.add(threads.submit((Callable<Void>) () -> {
                    while (!stop.get()) {
                        var entry = bank
                                ? payin(shop, seller, 1, PostingHarness.reference())
                                : request("suspense-assign", shop, debit(SUSPENSE, 1), credit(seller, 1))
                                        .build();
                        quiet.readLock().lock();
                        try {
                            postUntilAccepted(harness, entry, retried, longest);
                        } finally {
                            quiet.readLock().unlock();
                        }
                        posted.incrementAndGet();
                    }
                    return null;
                }));
            }

            var gaveWay = 0;
            try {
                for (int round = 0; round < ROUNDS; round++) {
                    quiet.writeLock().lock();
                    try {
                        for (int ahead = 3; ahead <= 12; ahead++) {
                            drop(harness, THIS_MONTH.plusMonths(ahead));
                        }
                    } finally {
                        quiet.writeLock().unlock();
                    }
                    var before = posted.get();
                    await(() -> posted.get() > before + POSTERS);
                    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                    while (true) {
                        try {
                            service.createMissing();
                            break;
                        } catch (LedgerBusyException e) {
                            gaveWay++;
                            assertThat(System.nanoTime())
                                    .as("the months were made in time")
                                    .isLessThan(deadline);
                            Thread.sleep(20);
                        }
                    }
                }
            } finally {
                stop.set(true);
            }
            for (var poster : posters) {
                poster.get(60, TimeUnit.SECONDS);
            }

            var sorted = creations.stream().sorted().toList();
            System.out.printf(
                    Locale.ROOT,
                    "PARTITIONS posts=%d retried=%d longestPostMs=%d gaveWay=%d created=%d createMsMedian=%.1f createMsMax=%.1f%n",
                    posted.get(),
                    retried.get(),
                    TimeUnit.NANOSECONDS.toMillis(longest.get()),
                    gaveWay,
                    sorted.size(),
                    sorted.get(sorted.size() / 2) / 1e6,
                    sorted.getLast() / 1e6);
            // The server's counter follows its log a little later.
            Thread.sleep(1_500);
            assertThat(deadlocksLogged(harness))
                    .as("deadlocks in the server's log")
                    .isEqualTo(loggedBefore);
            assertThat(deadlocks(harness)).as("pg_stat_database.deadlocks").isEqualTo(deadlocksBefore);
            assertThat(Duration.ofNanos(longest.get())).as("the longest post").isLessThan(Duration.ofSeconds(5));
            assertThat(service.monthsAhead()).isEqualTo(12);
            harness.assertBooksAreRight();
        }
    }

    /** Only RESOURCE_BUSY is sent again: it says that nothing was written and that the same call may work. */
    private static void postUntilAccepted(
            PostingHarness harness, PostEntryRequest entry, AtomicInteger retried, AtomicLong longest) {
        for (int attempt = 0; attempt < 50; attempt++) {
            var started = System.nanoTime();
            try {
                assertThat(harness.post(entry).hasEntry()).isTrue();
                return;
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.ABORTED) {
                    throw e;
                }
                retried.incrementAndGet();
            } finally {
                longest.accumulateAndGet(System.nanoTime() - started, Math::max);
            }
        }
        throw new AssertionError("Never accepted: " + entry.getIdempotencyKey());
    }

    /** Records how long each transaction that made a month took, from its start to the end of its commit. */
    private static PlatformUnitOfWork timingCreations(PlatformUnitOfWork units, List<Long> creations) {
        return new PlatformUnitOfWork() {
            @Override
            public <T> T execute(Function<LedgerSession, T> work) {
                var created = new AtomicBoolean();
                var started = System.nanoTime();
                var result = units.execute(session -> work.apply(watching(session, created)));
                if (created.get()) {
                    creations.add(System.nanoTime() - started);
                }
                return result;
            }
        };
    }

    private static LedgerSession watching(LedgerSession session, AtomicBoolean created) {
        return proxy(
                LedgerSession.class,
                session,
                (method, result) -> method.equals("partitions")
                        ? proxy(JournalPartitions.class, (JournalPartitions) result, (inner, value) -> {
                            if (inner.equals("create")) {
                                created.set(true);
                            }
                            return value;
                        })
                        : result);
    }

    private interface Then {
        Object apply(String method, Object result);
    }

    private static <T> T proxy(Class<T> type, T target, Then then) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, (self, method, arguments) -> {
                    try {
                        return then.apply(method.getName(), method.invoke(target, arguments));
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
    }

    private static void drop(PostingHarness harness, YearMonth month) throws SQLException {
        var suffix = String.format(Locale.ROOT, "_y%04dm%02d", month.getYear(), month.getMonthValue());
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement()) {
            try (var result = statement.executeQuery("SELECT to_regclass('ledger.postings" + suffix + "')")) {
                result.next();
                if (result.getString(1) == null) {
                    return;
                }
            }
            for (var table : List.of("postings", "journal_entries")) {
                statement.execute("ALTER TABLE ledger." + table + " DETACH PARTITION ledger." + table + suffix);
                statement.execute("DROP TABLE ledger." + table + suffix + " CASCADE");
            }
        }
    }

    private static long deadlocksLogged(PostingHarness harness) {
        return harness.database.getLogs().split("deadlock detected", -1).length - 1L;
    }

    private static long deadlocks(PostingHarness harness) {
        return harness.count("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()");
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("it happened in time").isLessThan(deadline);
            Thread.sleep(5);
        }
    }
}
