package dev.atlas.payments.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What each database role may do, on the migrated database and with no service in front of it. */
class RoleAcceptanceTest {

    private static final UUID SHOP = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static PostgreSQLContainer database;

    @BeforeAll
    static void start() throws SQLException {
        database = PaymentsUnderTest.startDatabase();
        PaymentsUnderTest.migrate(database);
        try (var connection = superuser();
                var statement = connection.createStatement()) {
            for (var shop : List.of(SHOP, OTHER)) {
                var payment = UUID.randomUUID();
                statement.execute("INSERT INTO payments.marketplace_accounts VALUES ('" + shop + "', '"
                        + UUID.randomUUID() + "', '" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "')");
                statement.execute("INSERT INTO payments.fee_rules VALUES ('" + shop + "', 100, 0)");
                statement.execute("INSERT INTO payments.seller_wallets VALUES ('" + UUID.randomUUID() + "', '" + shop
                        + "', '" + UUID.randomUUID() + "', '" + UUID.randomUUID() + "')");
                statement.execute(payment(payment, shop));
                statement.execute("INSERT INTO payments.state_changes (id, aggregate_id, aggregate_type,"
                        + " marketplace_id, to_state, at, cause) VALUES ('" + UUID.randomUUID() + "', '" + payment
                        + "', 'Payment', '" + shop + "', 'AWAITING_PAYMENT', now(), 'create')");
                statement.execute(command(shop.toString()));
                statement.execute("INSERT INTO payments.bank_credits (bank_reference, marketplace_id,"
                        + " virtual_account, amount_minor, value_at, sender_account_encrypted, sender_last_four,"
                        + " state) VALUES ('" + UUID.randomUUID() + "', '" + shop
                        + "', '1', 1, now(), '\\x00', '0000', 'MATCHED')");
            }
            // A credit that no marketplace has yet, and an operator's command.
            statement.execute("INSERT INTO payments.bank_credits (bank_reference, virtual_account, amount_minor,"
                    + " value_at, sender_account_encrypted, sender_last_four, state)"
                    + " VALUES ('unmatched', '2', 1, now(), '\\x00', '0000', 'UNMATCHED')");
            statement.execute(command("platform:operator"));
        }
    }

    @AfterAll
    static void stop() {
        database.close();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"payments", "command_log", "fee_rules", "marketplace_accounts", "seller_wallets", "state_changes"
            })
    void acceptance26_slice4_theTenantSeesNoRowWithoutTheSettingAndOnlyItsOwnWithIt(String table) throws SQLException {
        try (var connection = tenant()) {
            assertThat(count(connection, table)).isZero();

            connection.setAutoCommit(false);
            setMarketplace(connection, SHOP);
            assertThat(owners(connection, table)).containsExactly(SHOP.toString());
            connection.commit();

            // The setting ends with its transaction, and reads as empty afterwards.
            assertThat(count(connection, table)).isZero();
        }
    }

    @Test
    void acceptance26_slice4_theTenantCannotWriteForAnotherMarketplace() throws SQLException {
        try (var connection = tenant()) {
            connection.setAutoCommit(false);
            for (var statement : List.of(
                    payment(UUID.randomUUID(), OTHER),
                    command(OTHER.toString()),
                    command("platform:operator"),
                    "INSERT INTO payments.seller_wallets VALUES ('" + UUID.randomUUID() + "', '" + OTHER + "', '"
                            + UUID.randomUUID() + "', '" + UUID.randomUUID() + "')")) {
                setMarketplace(connection, SHOP);
                assertThatThrownBy(() -> execute(connection, statement)).hasMessageContaining("row-level security");
                connection.rollback();
            }
            setMarketplace(connection, SHOP);
            assertThat(update(
                            connection,
                            "UPDATE payments.payments SET state = 'EXPIRED' WHERE marketplace_id = '" + OTHER + "'"))
                    .isZero();
            // Its own it may.
            execute(connection, payment(UUID.randomUUID(), SHOP));
            connection.rollback();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SELECT * FROM payments.bank_credits",
                "SELECT count(*) FROM payments.outbox",
                "UPDATE payments.outbox SET published_at = now()",
                "DELETE FROM payments.payments",
                "UPDATE payments.fee_rules SET rate_bps = 0",
                "INSERT INTO payments.fee_rules VALUES ('00000000-0000-0000-0000-000000000000', 0, 0)",
                "UPDATE payments.payments SET amount_minor = 1",
                "CREATE TABLE payments.more (id int)"
            })
    void acceptance26_slice4_theTenantHasNoRightBeyondItsWork(String statement) throws SQLException {
        try (var connection = tenant()) {
            assertThatThrownBy(() -> execute(connection, statement)).hasMessageContaining("permission denied");
        }
    }

    @Test
    void slice4_theTenantMayOnlyInsertIntoTheOutbox() throws SQLException {
        try (var connection = tenant()) {
            connection.setAutoCommit(false);
            execute(connection, outbox());
            connection.rollback();
        }
    }

    @Test
    void slice4_thePlatformSeesEveryRowAndDeletesNone() throws SQLException {
        try (var connection =
                PaymentsUnderTest.connect(database, PaymentsUnderTest.PLATFORM, PaymentsUnderTest.PLATFORM_PASSWORD)) {
            assertThat(count(connection, "bank_credits")).isEqualTo(3);
            assertThat(count(connection, "command_log")).isEqualTo(3);
            assertThat(count(connection, "payments")).isEqualTo(2);
            connection.setAutoCommit(false);
            execute(connection, outbox());
            execute(connection, "UPDATE payments.outbox SET taken_at = now(), published_at = now()");
            connection.rollback();
            assertThatThrownBy(() -> execute(connection, "DELETE FROM payments.bank_credits"))
                    .hasMessageContaining("permission denied");
        }
    }

    @Test
    void slice4_theCheckerReadsEverythingButTheEncryptedColumnAndWritesNothing() throws SQLException {
        try (var connection =
                PaymentsUnderTest.connect(database, PaymentsUnderTest.CHECKER, PaymentsUnderTest.CHECKER_PASSWORD)) {
            for (var table : List.of(
                    "payments",
                    "fee_rules",
                    "marketplace_accounts",
                    "seller_wallets",
                    "command_log",
                    "state_changes",
                    "outbox")) {
                count(connection, table);
            }
            assertThat(count(connection, "payments")).isEqualTo(2);
            execute(connection, "SELECT bank_reference, amount_minor, sender_last_four FROM payments.bank_credits");
            assertThatThrownBy(() -> execute(connection, "SELECT sender_account_encrypted FROM payments.bank_credits"))
                    .hasMessageContaining("permission denied");
            assertThatThrownBy(() -> execute(connection, "UPDATE payments.payments SET state = 'HELD'"))
                    .hasMessageContaining("read-only");
        }
    }

    // A table added later without the policies would fail here.
    @Test
    void slice4_everyTableWithAMarketplaceAndTheCommandLogForceRowLevelSecurity() throws SQLException {
        try (var connection = superuser();
                var statement = connection.createStatement();
                var result = statement.executeQuery(
                        "SELECT relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                                + " WHERE n.nspname = 'payments' AND relkind = 'r'"
                                + " AND NOT (relrowsecurity AND relforcerowsecurity)"
                                + " AND (relname = 'command_log' OR EXISTS (SELECT 1 FROM pg_attribute a"
                                + " WHERE a.attrelid = c.oid AND a.attname = 'marketplace_id'))")) {
            assertThat(result.next())
                    .as("a table without forced row-level security")
                    .isFalse();
        }
    }

    private static Connection superuser() throws SQLException {
        return PaymentsUnderTest.connect(database, database.getUsername(), database.getPassword());
    }

    private static Connection tenant() throws SQLException {
        return PaymentsUnderTest.connect(database, PaymentsUnderTest.TENANT, PaymentsUnderTest.TENANT_PASSWORD);
    }

    private static String payment(UUID id, UUID shop) {
        return "INSERT INTO payments.payments (id, marketplace_id, seller_id, order_reference, scope,"
                + " idempotency_key, request_hash, amount_minor, fee_minor, currency, virtual_account, state,"
                + " expires_at, created_at) VALUES ('" + id + "', '" + shop + "', '" + UUID.randomUUID()
                + "', 'order', '" + shop + "', '" + id + "', '\\x00', 100, 1, 'SGD', '" + id
                + "', 'AWAITING_PAYMENT', now(), now())";
    }

    private static String command(String scope) {
        return "INSERT INTO payments.command_log (scope, idempotency_key, request_hash, result, created_at) VALUES ('"
                + scope + "', '" + UUID.randomUUID() + "', '\\x00', '{}', now())";
    }

    private static String outbox() {
        return "INSERT INTO payments.outbox (event_id, event_type, event_key, aggregate_version, payload) VALUES ('"
                + UUID.randomUUID() + "', 'PaymentCreated', 'key', 1, '\\x00')";
    }

    private static void setMarketplace(Connection connection, UUID shop) throws SQLException {
        execute(connection, "SELECT set_config('atlas.marketplace_id', '" + shop + "', true)");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int update(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            return statement.executeUpdate(sql);
        }
    }

    private static int count(Connection connection, String table) throws SQLException {
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT count(*) FROM payments." + table)) {
            result.next();
            return result.getInt(1);
        }
    }

    private static List<String> owners(Connection connection, String table) throws SQLException {
        var column = table.equals("command_log") ? "scope" : "marketplace_id";
        var owners = new ArrayList<String>();
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT " + column + " FROM payments." + table)) {
            while (result.next()) {
                owners.add(result.getString(1));
            }
        }
        return owners;
    }
}
