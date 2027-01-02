package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.rpc.ErrorInfo;
import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc.LedgerServiceBlockingStub;
import dev.atlas.contracts.ledger.v1.Money;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import dev.atlas.contracts.ledger.v1.Posting;
import dev.atlas.contracts.ledger.v1.Side;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The ledger on its own database, called over gRPC with a token of {@code payments} for a command and of {@code edge-api} for a query. The database clock can be moved, and the
 * {@code traceparent} of a call becomes the current span, which is what the Java agent does in the image.
 */
final class PostingHarness implements AutoCloseable {

    static final String BANK = LedgerUnderTest.BANK_SAFEGUARDING_ID;
    static final String SUSPENSE = "00000000-0000-7000-8000-000000000002";
    static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    final PostgreSQLContainer database;
    final ConfigurableApplicationContext ledger;
    final DatabaseClock clock = new DatabaseClock();
    private final ManagedChannel channel;
    private final LedgerServiceBlockingStub stub;

    private PostingHarness(
            int connections, List<String> settings, ApplicationContextInitializer<GenericApplicationContext> more) {
        database = LedgerUnderTest.startDatabase();
        LedgerUnderTest.migrate(database);
        // Before the service opens a connection, so that every session of the platform role has the search path.
        clock.install();
        ApplicationContextInitializer<GenericApplicationContext> beans = context -> {
            context.registerBean(TraceparentInterceptor.class);
        };
        var arguments = new ArrayList<>(settings);
        arguments.add("--LEDGER_DB_POOL_SIZE=" + connections);
        ledger = LedgerUnderTest.serve(database, arguments, beans, more);
        awaitAFullPool();
        channel = LedgerUnderTest.channel(ledger);
        var headers = new Metadata();
        headers.put(TraceparentInterceptor.HEADER, TRACEPARENT);
        stub = LedgerServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers), TestTokens.asTheRightCaller());
    }

    // The pool opens its connections after the start. On a slow machine, calls that arrive together before it is full
    // are turned away.
    private void awaitAFullPool() {
        var pool = ledger.getBean("platformDataSource", HikariDataSource.class);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (pool.getHikariPoolMXBean().getTotalConnections() < pool.getMaximumPoolSize()) {
            assertThat(System.nanoTime()).as("the pool filled in time").isLessThan(deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    // More connections than any test has threads, so that the calls of a concurrency test meet in the database and
    // not in the queue for a connection.
    static PostingHarness start() {
        return new PostingHarness(40, List.of(), context -> {});
    }

    static PostingHarness start(List<String> settings, ApplicationContextInitializer<GenericApplicationContext> beans) {
        return new PostingHarness(40, settings, beans);
    }

    static PostingHarness startWith(String... settings) {
        return new PostingHarness(40, List.of(settings), context -> {});
    }

    static PostingHarness startWithConnections(int connections) {
        return new PostingHarness(connections, List.of(), context -> {});
    }

    static PostingHarness startWithConnections(int connections, Duration connectionWait) {
        var wait = "--LEDGER_DB_CONNECTION_WAIT_MS=" + connectionWait.toMillis();
        return new PostingHarness(connections, List.of(wait), context -> {});
    }

    @Override
    public void close() {
        channel.shutdownNow();
        ledger.close();
        database.stop();
    }

    LedgerServiceBlockingStub stub() {
        return stub.withDeadlineAfter(60, TimeUnit.SECONDS);
    }

    /** A stub that sends this token and nothing of its own, or no token at all for {@code null}. */
    LedgerServiceBlockingStub stubWith(String token) {
        var bare = LedgerServiceGrpc.newBlockingStub(channel).withDeadlineAfter(60, TimeUnit.SECONDS);
        return token == null ? bare : bare.withInterceptors(TestTokens.bearer(token));
    }

    String open(UUID marketplace, String type) {
        return stub().openAccount(opening("account:" + UUID.randomUUID(), marketplace, type))
                .getAccountId();
    }

    static OpenAccountRequest opening(String key, UUID marketplace, String type) {
        return OpenAccountRequest.newBuilder()
                .setIdempotencyKey(key)
                .setMarketplaceId(marketplace == null ? "" : marketplace.toString())
                .setType(type)
                .setOwnerRef("owner-1")
                .setCurrency("SGD")
                .build();
    }

    PostEntryResponse post(PostEntryRequest request) {
        return stub().postEntry(request);
    }

    /** Posts and expects an entry. */
    Entry entry(PostEntryRequest request) {
        var response = post(request);
        assertThat(response.hasEntry())
                .as("an entry for %s", request.getIdempotencyKey())
                .isTrue();
        return response.getEntry();
    }

    long balance(String account) {
        return stub().getBalance(LedgerUnderTest.balanceOf(account))
                .getBalance()
                .getAmountMinor();
    }

    static Posting debit(String account, long minor) {
        return posting(account, Side.SIDE_DEBIT, minor);
    }

    static Posting credit(String account, long minor) {
        return posting(account, Side.SIDE_CREDIT, minor);
    }

    private static Posting posting(String account, Side side, long minor) {
        return Posting.newBuilder()
                .setAccountId(account)
                .setSide(side)
                .setAmount(Money.newBuilder().setAmountMinor(minor).setCurrency("SGD"))
                .build();
    }

    static PostEntryRequest.Builder request(String kind, UUID marketplace, Posting... postings) {
        return PostEntryRequest.newBuilder()
                .setIdempotencyKey(kind + ":" + UUID.randomUUID())
                .setMarketplaceId(marketplace == null ? "" : marketplace.toString())
                .setKind(kind)
                .addAllPostings(List.of(postings));
    }

    /** Money arrives at the bank for a seller. */
    static PostEntryRequest payin(UUID marketplace, String seller, long minor, String bankReference) {
        return request("payin", marketplace, debit(BANK, minor), credit(seller, minor))
                .setIdempotencyKey("payin:" + bankReference + ":" + UUID.randomUUID())
                .setBankReference(bankReference)
                .build();
    }

    static PostEntryRequest reversal(
            UUID marketplace, String seller, long minor, String bankReference, String reversed, long expectedNet) {
        return request("payin-reverse", marketplace, debit(seller, minor), credit(BANK, minor))
                .setBankReference(bankReference)
                .setReversesEntryId(reversed)
                .setExpectedNetMinor(expectedNet)
                .build();
    }

    static String reference() {
        return "BANK-" + UUID.randomUUID();
    }

    /** A seller account with money on it. */
    String funded(UUID marketplace, String type, long minor) {
        var account = open(marketplace, type);
        entry(payin(marketplace, account, minor, reference()));
        return account;
    }

    static void assertFails(Runnable call, Status.Code status, String reason) {
        var failure = failureOf(call);
        assertThat(failure.getStatus().getCode()).isEqualTo(status);
        assertThat(reasonOf(failure)).isEqualTo(reason);
    }

    static StatusRuntimeException failureOf(Runnable call) {
        try {
            call.run();
        } catch (StatusRuntimeException e) {
            return e;
        }
        throw new AssertionError("The call did not fail");
    }

    /** The detail code of the ErrorInfo; empty when there is none. */
    static String reasonOf(StatusRuntimeException failure) {
        var status = StatusProto.fromThrowable(failure);
        if (status == null || status.getDetailsCount() == 0) {
            return "";
        }
        try {
            return status.getDetails(0).unpack(ErrorInfo.class).getReason();
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    Connection connect(String role, String password) throws SQLException {
        return LedgerUnderTest.connect(database, role, password);
    }

    /** Returns once a call of the service is waiting for a lock in the database. */
    void awaitALockWait() throws SQLException, InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        // Only a superuser sees what another role's session is waiting for.
        try (var connection = connect(database.getUsername(), database.getPassword());
                var statement = connection.createStatement()) {
            while (true) {
                try (var result = statement.executeQuery("SELECT count(*) FROM pg_stat_activity"
                        + " WHERE usename = 'ledger_platform' AND wait_event_type = 'Lock'"
                        + " AND application_name LIKE '%JDBC%'")) {
                    assertThat(result.next()).isTrue();
                    // The test's own sessions of this role never wait.
                    if (result.getLong(1) > 0) {
                        return;
                    }
                }
                assertThat(System.nanoTime()).as("a call waited for a lock").isLessThan(deadline);
                Thread.sleep(20);
            }
        }
    }

    /** One number, read with the checker role. */
    long count(String query, Object... parameters) {
        try (var connection = connect(LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD);
                var statement = connection.prepareStatement(query)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Everything a posting writes, as counts and sums, to show that a call wrote nothing. */
    List<Long> written() {
        var counts = new ArrayList<Long>();
        for (var query : List.of(
                "SELECT count(*) FROM ledger.journal_entries",
                "SELECT count(*) FROM ledger.postings",
                "SELECT count(*) FROM ledger.entry_answers",
                "SELECT count(*) FROM ledger.bank_movements",
                "SELECT count(*) FROM ledger.outbox",
                "SELECT count(*) FROM ledger.reversed_entries",
                "SELECT coalesce(sum(version), 0) FROM ledger.accounts")) {
            counts.add(count(query));
        }
        return counts;
    }

    /** I1 to I4, and what goes with them, recomputed from the rows. */
    void assertBooksAreRight() {
        assertThat(count("SELECT count(*) FROM (SELECT entry_id FROM ledger.postings GROUP BY entry_id, currency"
                        + " HAVING sum(CASE side WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0) u"))
                .as("I1: entries that do not balance")
                .isZero();
        assertThat(count("SELECT count(*) FROM ledger.accounts WHERE NOT allow_negative AND balance_minor < 0"))
                .as("I3: accounts below their limit")
                .isZero();
        assertThat(count("SELECT count(*) FROM ledger.accounts a WHERE a.balance_minor <> coalesce("
                        + "(SELECT sum(CASE WHEN p.side = a.normal_side THEN p.amount_minor ELSE -p.amount_minor END)"
                        + " FROM ledger.postings p WHERE p.account_id = a.id), 0)"))
                .as("stored balances that differ from their postings")
                .isZero();
        assertThat(count("SELECT sum(CASE WHEN type = 'BANK_SAFEGUARDING' THEN balance_minor ELSE -balance_minor END)"
                        + " FROM ledger.accounts"))
                .as("I4: the bank account less all the others")
                .isZero();
        assertThat(count("SELECT count(*) FROM ledger.bank_movements m WHERE m.net_minor <> coalesce("
                        + "(SELECT sum(CASE p.side WHEN 'DEBIT' THEN p.amount_minor ELSE -p.amount_minor END)"
                        + " FROM ledger.journal_entries e JOIN ledger.postings p ON p.entry_id = e.id"
                        + " JOIN ledger.accounts a ON a.id = p.account_id"
                        + " WHERE a.type = 'BANK_SAFEGUARDING' AND e.bank_reference = m.bank_reference), 0)"))
                .as("nets that differ from their postings")
                .isZero();
        assertThat(count("SELECT count(*) FROM ledger.postings p JOIN ledger.journal_entries e ON e.id = p.entry_id"
                        + " WHERE p.marketplace_id IS DISTINCT FROM e.marketplace_id"))
                .as("postings without their entry's marketplace")
                .isZero();
        assertThat(count("SELECT count(*) FROM ledger.accounts a WHERE a.last_entry_id IS DISTINCT FROM"
                        + " (SELECT p.entry_id FROM ledger.postings p WHERE p.account_id = a.id"
                        + " ORDER BY p.entry_id DESC LIMIT 1)"))
                .as("accounts whose last entry is not that of their postings")
                .isZero();
        var entries = count("SELECT count(*) FROM ledger.journal_entries");
        assertThat(count("SELECT count(*) FROM ledger.entry_answers WHERE entry_id IS NOT NULL"))
                .as("one answer for each entry")
                .isEqualTo(entries);
        assertThat(count("SELECT count(*) FROM ledger.outbox"))
                .as("one event for each entry")
                .isEqualTo(entries);
        var trial = stub().trialBalance(dev.atlas.contracts.ledger.v1.TrialBalanceRequest.getDefaultInstance());
        assertThat(trial.getDifference().getAmountMinor()).as("trial balance").isZero();
    }

    /**
     * The database's clock as the service sees it. The service reads {@code clock_timestamp()}, and the platform role
     * finds the test's function of that name first, so a test can move the clock or make it crawl.
     */
    final class DatabaseClock {

        void moveTo(Instant instant) {
            asSuperuser("UPDATE public.test_clock SET ahead = '" + instant + "' - pg_catalog.clock_timestamp()");
        }

        /** From now on each reading is one microsecond after the one before, starting at {@code instant}. */
        void crawlFrom(Instant instant) {
            asSuperuser(
                    "ALTER SEQUENCE public.test_tick RESTART",
                    "UPDATE public.test_clock SET crawl_from = '" + instant + "'");
        }

        void reset() {
            asSuperuser("UPDATE public.test_clock SET ahead = '0', crawl_from = NULL");
        }

        private void install() {
            asSuperuser(
                    "CREATE TABLE public.test_clock (ahead interval NOT NULL, crawl_from timestamptz)",
                    "INSERT INTO public.test_clock VALUES ('0', NULL)",
                    "CREATE SEQUENCE public.test_tick",
                    "CREATE FUNCTION public.clock_timestamp() RETURNS timestamptz LANGUAGE sql VOLATILE AS $$"
                            + " SELECT CASE WHEN crawl_from IS NULL THEN pg_catalog.clock_timestamp() + ahead"
                            + " ELSE crawl_from + nextval('public.test_tick') * interval '1 microsecond' END"
                            + " FROM public.test_clock $$",
                    "GRANT SELECT ON public.test_clock TO ledger_platform",
                    "GRANT USAGE ON SEQUENCE public.test_tick TO ledger_platform",
                    "ALTER ROLE ledger_platform IN DATABASE ledger SET search_path = public, pg_catalog");
        }

        private void asSuperuser(String... statements) {
            try (var connection = connect(database.getUsername(), database.getPassword());
                    var statement = connection.createStatement()) {
                for (var sql : statements) {
                    statement.execute(sql);
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @GlobalServerInterceptor
    static final class TraceparentInterceptor implements ServerInterceptor {

        static final Metadata.Key<String> HEADER = Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);

        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(
                ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
            var header = headers.get(HEADER);
            var listener = next.startCall(call, headers);
            if (header == null) {
                return listener;
            }
            var fields = header.split("-");
            var span = Span.wrap(SpanContext.createFromRemoteParent(
                    fields[1], fields[2], TraceFlags.fromHex(fields[3], 0), TraceState.getDefault()));
            // A unary method runs when the client half-closes.
            return new SimpleForwardingServerCallListener<>(listener) {
                @Override
                public void onHalfClose() {
                    try (var scope = span.makeCurrent()) {
                        super.onHalfClose();
                    }
                }
            };
        }
    }
}
