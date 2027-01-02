package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.LedgerUnderTest.BANK_SAFEGUARDING_ID;
import static dev.atlas.ledger.integration.LedgerUnderTest.balanceOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc.LedgerServiceBlockingStub;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The migration, the two roles and GetBalance, on one database. */
class LedgerIntegrationTest {

    private static PostgreSQLContainer database;
    private static ConfigurableApplicationContext ledger;
    private static ManagedChannel channel;
    private static LedgerServiceBlockingStub stub;

    @BeforeAll
    static void start() {
        database = LedgerUnderTest.startDatabase();
        LedgerUnderTest.migrate(database);
        ledger = LedgerUnderTest.serve(database);
        channel = LedgerUnderTest.channel(ledger);
        stub = LedgerServiceGrpc.newBlockingStub(channel);
    }

    @AfterAll
    static void stop() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (ledger != null) {
            ledger.close();
        }
        if (database != null) {
            database.stop();
        }
    }

    @Test
    void theMigrationCreatesThePlatformAccounts() throws SQLException {
        var rows = new ArrayList<String>();
        try (var connection = runtime();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT id, type, normal_side, allow_negative, currency,"
                        + " balance_minor, marketplace_id FROM ledger.accounts ORDER BY id")) {
            while (result.next()) {
                var columns = new ArrayList<String>();
                for (int column = 1; column <= 7; column++) {
                    columns.add(result.getString(column));
                }
                rows.add(String.join(" ", columns));
            }
        }

        assertThat(rows)
                .containsExactly(
                        BANK_SAFEGUARDING_ID + " BANK_SAFEGUARDING DEBIT t SGD 0 null",
                        "00000000-0000-7000-8000-000000000002 SUSPENSE CREDIT t SGD 0 null",
                        "00000000-0000-7000-8000-000000000003 REFUNDS_IN_TRANSIT CREDIT f SGD 0 null");
    }

    @Test
    void theMigrationStepCanRunAgain() {
        LedgerUnderTest.migrate(database);
    }

    @Test
    void anAccountThatMayNotGoBelowZeroCannot() throws SQLException {
        try (var connection =
                        LedgerUnderTest.connect(database, LedgerUnderTest.MIGRATOR, LedgerUnderTest.MIGRATOR_PASSWORD);
                var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate(
                            "UPDATE ledger.accounts SET balance_minor = -1" + " WHERE type = 'REFUNDS_IN_TRANSIT'"))
                    .hasMessageContaining("accounts_balance_limit");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "CREATE TABLE ledger.extra (id int)",
                "CREATE TABLE public.extra (id int)",
                "CREATE TEMPORARY TABLE extra (id int)",
                "ALTER TABLE ledger.accounts ADD COLUMN extra int",
                "DROP TABLE ledger.accounts",
                "CREATE SCHEMA extra"
            })
    void theRuntimeRoleCannotChangeTheSchema(String ddl) throws SQLException {
        try (var connection = runtime();
                var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute(ddl))
                    .isInstanceOfSatisfying(
                            SQLException.class,
                            // 42501 is insufficient_privilege.
                            e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
    }

    // The architecture, section 7.5. The server ignores the TCP settings on a local socket; this is a TCP connection.
    @ParameterizedTest
    @CsvSource({
        "lock_timeout, 2s",
        "statement_timeout, 5s",
        "idle_in_transaction_session_timeout, 10s",
        "tcp_keepalives_idle, 5",
        "tcp_keepalives_interval, 2",
        "tcp_keepalives_count, 3",
        "tcp_user_timeout, 10000"
    })
    void theRuntimeRoleHasItsTimeouts(String setting, String value) throws SQLException {
        try (var connection = runtime();
                var statement = connection.createStatement();
                var result = statement.executeQuery("SHOW " + setting)) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo(value);
        }
    }

    @Test
    void getBalanceAnswersForTheBankSafeguardingAccount() {
        var response = stub().getBalance(balanceOf(BANK_SAFEGUARDING_ID));

        assertThat(response.getAccountId()).isEqualTo(BANK_SAFEGUARDING_ID);
        assertThat(response.getType()).isEqualTo("BANK_SAFEGUARDING");
        assertThat(response.getBalance().getAmountMinor()).isZero();
        assertThat(response.getBalance().getCurrency()).isEqualTo("SGD");
    }

    @Test
    void getBalanceAnswersNotFoundForAnUnknownAccount() {
        assertStatus("00000000-0000-7000-8000-0000000000ff", Status.Code.NOT_FOUND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "abc", "1-1-1-1-1"})
    void getBalanceAnswersInvalidArgumentForAMalformedId(String id) {
        assertStatus(id, Status.Code.INVALID_ARGUMENT);
    }

    private static void assertStatus(String accountId, Status.Code code) {
        assertThatThrownBy(() -> stub().getBalance(balanceOf(accountId)))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(code));
    }

    private static LedgerServiceBlockingStub stub() {
        return stub.withDeadlineAfter(20, TimeUnit.SECONDS);
    }

    private static java.sql.Connection runtime() throws SQLException {
        return LedgerUnderTest.connect(database, LedgerUnderTest.RUNTIME, LedgerUnderTest.RUNTIME_PASSWORD);
    }
}
