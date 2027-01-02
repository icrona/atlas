package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.LedgerUnderTest.BANK_SAFEGUARDING_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.AccountId;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The journal's tables, privileges, row-level security and partitions. */
class JournalDatabaseIntegrationTest {

    private static final YearMonth THIS_MONTH = YearMonth.now(ZoneOffset.UTC);

    private static final UUID MARKETPLACE_A = UUID.randomUUID();
    private static final UUID MARKETPLACE_B = UUID.randomUUID();
    private static final UUID ACCOUNT_A = UUID.randomUUID();
    private static final UUID ACCOUNT_B = UUID.randomUUID();
    private static final UUID ENTRY_A = idIn(THIS_MONTH);
    private static final UUID ENTRY_B = idIn(THIS_MONTH);
    private static final UUID PLATFORM_ENTRY = idIn(THIS_MONTH);

    private static PostgreSQLContainer database;
    private static ConfigurableApplicationContext ledger;

    @BeforeAll
    static void start() throws SQLException {
        database = LedgerUnderTest.startDatabase();
        LedgerUnderTest.migrate(database);
        ledger = LedgerUnderTest.serve(database);
        try (var connection = platform()) {
            insertAccount(connection, ACCOUNT_A, MARKETPLACE_A);
            insertAccount(connection, ACCOUNT_B, MARKETPLACE_B);
            insertEntry(connection, ENTRY_A, MARKETPLACE_A, ACCOUNT_A);
            insertEntry(connection, ENTRY_B, MARKETPLACE_B, ACCOUNT_B);
            insertEntry(connection, PLATFORM_ENTRY, null, UUID.fromString(BANK_SAFEGUARDING_ID));
        }
    }

    @AfterAll
    static void stop() {
        if (ledger != null) {
            ledger.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "ledger_platform | UPDATE ledger.journal_entries SET reason = 'x'",
                "ledger_platform | DELETE FROM ledger.journal_entries",
                "ledger_platform | TRUNCATE ledger.journal_entries CASCADE",
                "ledger_platform | UPDATE ledger.postings SET amount_minor = 2",
                "ledger_platform | DELETE FROM ledger.postings",
                "ledger_platform | UPDATE ledger.accounts SET marketplace_id = NULL",
                "ledger_platform | DELETE FROM ledger.accounts",
                "ledger_platform | UPDATE ledger.entry_answers SET refusal = 'x'",
                "ledger_platform | DELETE FROM ledger.entry_answers",
                "ledger_platform | DELETE FROM ledger.bank_movements",
                "ledger_platform | DELETE FROM ledger.outbox",
                "ledger_platform | DELETE FROM ledger.reversed_entries",
                "ledger_tenant   | UPDATE ledger.journal_entries SET reason = 'x'",
                "ledger_tenant   | DELETE FROM ledger.journal_entries",
                "ledger_tenant   | UPDATE ledger.postings SET amount_minor = 2",
                "ledger_tenant   | DELETE FROM ledger.postings",
                "ledger_tenant   | UPDATE ledger.accounts SET balance_minor = 2",
                "ledger_tenant   | SELECT * FROM ledger.entry_answers",
                "ledger_tenant   | SELECT * FROM ledger.bank_movements",
                "ledger_tenant   | SELECT * FROM ledger.outbox",
                "ledger_tenant   | SELECT * FROM ledger.reversed_entries",
                "ledger_tenant   | SELECT ledger.create_month_partitions(current_date)"
            })
    void aRuntimeRoleCannotDoWhatThePostingDoesNotNeed(String role, String statement) {
        assertNotPermitted(role, statement);
    }

    // A partition is a table of its own. A right on it would go round the parent's policies and privileges.
    @ParameterizedTest
    @ValueSource(strings = {"ledger_platform", "ledger_tenant", "ledger_checker"})
    void noRuntimeRoleReachesAPartitionDirectly(String role) {
        assertNotPermitted(role, "SELECT * FROM ledger." + partition("journal_entries", THIS_MONTH));
        assertNotPermitted(role, "DELETE FROM ledger." + partition("postings", THIS_MONTH));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE ledger.accounts SET balance_minor = 1",
                "INSERT INTO ledger.bank_movements (bank_reference) VALUES ('checker')",
                "DELETE FROM ledger.journal_entries",
                "UPDATE ledger.outbox SET published_at = now()"
            })
    void theCheckerCannotWrite(String statement) {
        assertNotPermitted("ledger_checker", statement);
    }

    @Test
    void theCheckerAndThePlatformSeeEveryRow() throws SQLException {
        for (var role : List.of("ledger_checker", "ledger_platform")) {
            try (var connection = connect(role)) {
                assertThat(ids(connection, "SELECT id FROM ledger.journal_entries"))
                        .contains(ENTRY_A, ENTRY_B, PLATFORM_ENTRY);
                assertThat(ids(connection, "SELECT entry_id FROM ledger.postings"))
                        .contains(ENTRY_A, ENTRY_B, PLATFORM_ENTRY);
                assertThat(ids(connection, "SELECT id FROM ledger.accounts")).contains(ACCOUNT_A, ACCOUNT_B);
            }
        }
    }

    @Test
    void theTenantRoleSeesItsMarketplaceOnlyAndNothingWithoutTheSetting() throws SQLException {
        try (var connection = connect("ledger_tenant")) {
            assertSeesNothing(connection);

            connection.setAutoCommit(false);
            setMarketplace(connection, MARKETPLACE_A);
            assertThat(ids(connection, "SELECT id FROM ledger.journal_entries"))
                    .contains(ENTRY_A)
                    .doesNotContain(ENTRY_B, PLATFORM_ENTRY);
            assertThat(ids(connection, "SELECT entry_id FROM ledger.postings"))
                    .contains(ENTRY_A)
                    .doesNotContain(ENTRY_B, PLATFORM_ENTRY);
            assertThat(ids(connection, "SELECT id FROM ledger.accounts")).containsExactly(ACCOUNT_A);
            connection.commit();
            connection.setAutoCommit(true);

            // The same session, whose setting now reads as an empty string.
            assertSeesNothing(connection);
        }
    }

    // Its own marketplace is set, so it is the missing right that refuses, not a policy.
    @Test
    void theTenantRoleCannotInsertAJournalRow() throws SQLException {
        try (var connection = connect("ledger_tenant")) {
            connection.setAutoCommit(false);
            for (var table : List.of("journal_entries", "postings")) {
                setMarketplace(connection, MARKETPLACE_A);
                assertThatThrownBy(() -> {
                            try (var statement = connection.createStatement()) {
                                statement.execute("INSERT INTO ledger." + table + " DEFAULT VALUES");
                            }
                        })
                        .isInstanceOfSatisfying(
                                SQLException.class,
                                e -> assertThat(e.getSQLState()).isEqualTo("42501"));
                connection.rollback();
            }
        }
    }

    @Test
    void theTenantUnitOfWorkCannotSeeAPlatformAccount() {
        var tenant = ledger.getBean(TenantUnitOfWork.class);
        var bank = UUID.fromString(BANK_SAFEGUARDING_ID);

        assertThat(tenant.<Boolean>execute(MARKETPLACE_A, session -> sees(session, bank)))
                .isFalse();
    }

    @Test
    void theTenantUnitOfWorkSeesItsMarketplaceOnlyAndLeavesNoSettingBehind() {
        var tenant = ledger.getBean(TenantUnitOfWork.class);

        for (int round = 0; round < 3; round++) {
            assertThat(tenant.<Boolean>execute(MARKETPLACE_A, session -> sees(session, ACCOUNT_A)))
                    .isTrue();
            assertThat(tenant.<Boolean>execute(MARKETPLACE_A, session -> sees(session, ACCOUNT_B)))
                    .isFalse();
            assertThat(tenant.<Boolean>execute(MARKETPLACE_B, session -> sees(session, ACCOUNT_B)))
                    .isTrue();
        }
        var platform = ledger.getBean(PlatformUnitOfWork.class);
        assertThat(platform.<Boolean>execute(session -> sees(session, ACCOUNT_A) && sees(session, ACCOUNT_B)))
                .isTrue();
    }

    @Test
    void thereArePartitionsForThisMonthAndTheNextTwo() throws SQLException {
        var expected = new ArrayList<String>();
        for (var table : List.of("journal_entries", "postings")) {
            for (int ahead = 0; ahead <= 2; ahead++) {
                expected.add(partition(table, THIS_MONTH.plusMonths(ahead)));
            }
        }

        assertThat(partitions()).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void anIdOfNextMonthLandsInNextMonthsPartitionFromItsFirstMillisecond() throws SQLException {
        var next = THIS_MONTH.plusMonths(1);
        var first = idAt(startOf(next), 0);
        var lastOfThisMonth = idAt(startOf(next).minusMillis(1), 0xfff);
        try (var connection = platform()) {
            insertEntry(connection, first, MARKETPLACE_A, ACCOUNT_A);
            insertEntry(connection, lastOfThisMonth, MARKETPLACE_A, ACCOUNT_A);

            assertThat(partitionOf(connection, "journal_entries", "id", first))
                    .isEqualTo(partition("journal_entries", next));
            assertThat(partitionOf(connection, "postings", "entry_id", first)).isEqualTo(partition("postings", next));
            assertThat(partitionOf(connection, "journal_entries", "id", lastOfThisMonth))
                    .isEqualTo(partition("journal_entries", THIS_MONTH));
        }
    }

    @Test
    void anEntryMayReverseOneOfAnotherMonthButNotOneThatIsNotThere() throws SQLException {
        var reversal = "INSERT INTO ledger.journal_entries (id, idempotency_key, request_hash, kind, effective_at,"
                + " reverses_entry_id) VALUES (?, 'k', ''::bytea, 'test', now(), ?)";
        try (var connection = platform();
                var statement = connection.prepareStatement(reversal)) {
            statement.setObject(1, idIn(THIS_MONTH.plusMonths(1)));
            statement.setObject(2, PLATFORM_ENTRY);
            assertThat(statement.executeUpdate()).isEqualTo(1);

            statement.setObject(1, idIn(THIS_MONTH));
            statement.setObject(2, idIn(THIS_MONTH));
            assertThatThrownBy(statement::executeUpdate).hasMessageContaining("journal_entries_reverses_fkey");
        }
    }

    @Test
    void aPostingCannotNameAnotherMarketplaceThanItsEntrys() throws SQLException {
        var posting = "INSERT INTO ledger.postings (entry_id, id, marketplace_id, account_id, side, amount_minor,"
                + " currency) VALUES (?, ?, ?, ?, 'DEBIT', 1, 'SGD')";
        try (var connection = platform();
                var statement = connection.prepareStatement(posting)) {
            statement.setObject(2, idIn(THIS_MONTH));
            statement.setObject(4, ACCOUNT_A);
            // An entry of another marketplace, then an entry of none.
            for (var entry : List.of(ENTRY_A, PLATFORM_ENTRY)) {
                statement.setObject(1, entry);
                statement.setObject(3, MARKETPLACE_B);
                assertThatThrownBy(statement::executeUpdate).hasMessageContaining("postings_entry_marketplace_fkey");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BANK_SAFEGUARDING", "SUSPENSE", "REFUNDS_IN_TRANSIT"})
    void thereIsOnePlatformAccountOfEachType(String type) throws SQLException {
        try (var connection = platform();
                var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO ledger.accounts (id, type, currency,"
                            + " normal_side, allow_negative) VALUES (gen_random_uuid(), '" + type
                            + "', 'SGD', 'DEBIT', true)"))
                    .hasMessageContaining("accounts_platform_type_currency");
        }
    }

    // The leader's job, which runs as the platform role.
    @Test
    void thePlatformRoleCanCreateAMonthAheadAndCallAgain() throws SQLException {
        var ahead = THIS_MONTH.plusMonths(3);
        try (var connection = platform();
                var statement = connection.createStatement()) {
            var call = "SELECT ledger.create_month_partitions(DATE '" + ahead.atDay(1) + "')";
            statement.execute(call);
            statement.execute(call);
            assertThat(partitions()).contains(partition("journal_entries", ahead), partition("postings", ahead));
            insertEntry(connection, idIn(ahead), MARKETPLACE_A, ACCOUNT_A);

            for (var month : List.of(THIS_MONTH.minusMonths(1), THIS_MONTH.plusMonths(13))) {
                assertThatThrownBy(() -> statement.execute(
                                "SELECT ledger.create_month_partitions(DATE '" + month.atDay(1) + "')"))
                        .hasMessageContaining("is not between the current month");
            }
        } finally {
            dropPartitions(ahead);
        }
    }

    @Test
    void theMigrationsRunOnTopOfTheFirstOne() throws SQLException {
        try (var earlier = LedgerUnderTest.startDatabase()) {
            Flyway.configure()
                    .dataSource(
                            LedgerUnderTest.url(earlier), LedgerUnderTest.MIGRATOR, LedgerUnderTest.MIGRATOR_PASSWORD)
                    .defaultSchema("ledger")
                    .target("1")
                    .load()
                    .migrate();

            LedgerUnderTest.migrate(earlier);

            try (var connection =
                    LedgerUnderTest.connect(earlier, LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD)) {
                assertThat(ids(connection, "SELECT id FROM ledger.accounts")).hasSize(3);
                assertThat(ids(connection, "SELECT id FROM ledger.journal_entries"))
                        .isEmpty();
            }
        }
    }

    private static boolean sees(LedgerSession session, UUID account) {
        return session.accounts().findById(new AccountId(account)).isPresent();
    }

    private static void assertSeesNothing(Connection connection) throws SQLException {
        assertThat(ids(connection, "SELECT id FROM ledger.journal_entries")).isEmpty();
        assertThat(ids(connection, "SELECT entry_id FROM ledger.postings")).isEmpty();
        assertThat(ids(connection, "SELECT id FROM ledger.accounts")).isEmpty();
    }

    private static void assertNotPermitted(String role, String statement) {
        assertThatThrownBy(() -> {
                    try (var connection = connect(role);
                            var sql = connection.createStatement()) {
                        // So that the checker is refused for the right it lacks, not for its read-only default.
                        sql.execute("SET default_transaction_read_only = off");
                        sql.execute(statement);
                    }
                })
                .isInstanceOfSatisfying(
                        // 42501 is insufficient_privilege.
                        SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("42501"));
    }

    private static Connection connect(String role) throws SQLException {
        var password = switch (role) {
            case LedgerUnderTest.PLATFORM -> LedgerUnderTest.PLATFORM_PASSWORD;
            case LedgerUnderTest.TENANT -> LedgerUnderTest.TENANT_PASSWORD;
            case LedgerUnderTest.CHECKER -> LedgerUnderTest.CHECKER_PASSWORD;
            case LedgerUnderTest.MIGRATOR -> LedgerUnderTest.MIGRATOR_PASSWORD;
            default -> throw new IllegalArgumentException(role);
        };
        return LedgerUnderTest.connect(database, role, password);
    }

    private static Connection platform() throws SQLException {
        return connect(LedgerUnderTest.PLATFORM);
    }

    private static void setMarketplace(Connection connection, UUID marketplace) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT set_config('atlas.marketplace_id', ?, true)")) {
            statement.setString(1, marketplace.toString());
            statement.execute();
        }
    }

    private static void insertAccount(Connection connection, UUID id, UUID marketplace) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO ledger.accounts (id, marketplace_id, type,"
                + " currency, normal_side, allow_negative) VALUES (?, ?, 'SELLER_PENDING', 'SGD', 'CREDIT', false)")) {
            statement.setObject(1, id);
            statement.setObject(2, marketplace);
            statement.executeUpdate();
        }
    }

    /** An entry with one posting. It does not balance, which no rule of the database checks. */
    private static void insertEntry(Connection connection, UUID id, UUID marketplace, UUID account)
            throws SQLException {
        try (var entry = connection.prepareStatement("INSERT INTO ledger.journal_entries (id, idempotency_key,"
                        + " request_hash, marketplace_id, kind, effective_at)"
                        + " VALUES (?, ?, ''::bytea, ?, 'test', now())");
                var posting = connection.prepareStatement("INSERT INTO ledger.postings (entry_id, id, marketplace_id,"
                        + " account_id, side, amount_minor, currency) VALUES (?, ?, ?, ?, 'DEBIT', 1, 'SGD')")) {
            entry.setObject(1, id);
            entry.setString(2, id.toString());
            entry.setObject(3, marketplace);
            entry.executeUpdate();
            posting.setObject(1, id);
            posting.setObject(2, idIn(THIS_MONTH));
            posting.setObject(3, marketplace);
            posting.setObject(4, account);
            posting.executeUpdate();
        }
    }

    private static List<UUID> ids(Connection connection, String query) throws SQLException {
        var ids = new ArrayList<UUID>();
        try (var statement = connection.createStatement();
                var result = statement.executeQuery(query)) {
            while (result.next()) {
                ids.add(result.getObject(1, UUID.class));
            }
        }
        return ids;
    }

    private static List<String> partitions() throws SQLException {
        var names = new ArrayList<String>();
        try (var connection = platform();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT c.relname FROM pg_inherits i"
                        + " JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_class p ON p.oid = i.inhparent"
                        + " WHERE p.relname IN ('journal_entries', 'postings') AND c.relkind = 'r'")) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        }
        return names;
    }

    private static String partitionOf(Connection connection, String table, String column, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT c.relname FROM ledger." + table
                + " t JOIN pg_class c ON c.oid = t.tableoid WHERE t." + column + " = ?")) {
            statement.setObject(1, id);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getString(1);
            }
        }
    }

    // So that the other tests find three months again.
    private static void dropPartitions(YearMonth month) throws SQLException {
        try (var connection = connect(LedgerUnderTest.MIGRATOR);
                var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE ledger.postings DETACH PARTITION ledger." + partition("postings", month));
            statement.execute("DROP TABLE ledger." + partition("postings", month));
            statement.execute("ALTER TABLE ledger.journal_entries DETACH PARTITION ledger."
                    + partition("journal_entries", month));
            statement.execute("DROP TABLE ledger." + partition("journal_entries", month) + " CASCADE");
        }
    }

    private static String partition(String table, YearMonth month) {
        return table + month.format(DateTimeFormatter.ofPattern("'_y'uuuu'm'MM"));
    }

    private static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static UUID idIn(YearMonth month) {
        return idAt(
                startOf(month).plusSeconds(3600), ThreadLocalRandom.current().nextInt(0x1000));
    }

    // A UUID version 7: 48 bits of milliseconds, the version, 12 random bits, the variant, 62 random bits.
    private static UUID idAt(Instant instant, int random) {
        long high = (instant.toEpochMilli() << 16) | 0x7000L | random;
        long low = (ThreadLocalRandom.current().nextLong() >>> 2) | Long.MIN_VALUE;
        return new UUID(high, low);
    }
}
