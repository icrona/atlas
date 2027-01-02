package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** The migration that lists the reversed entries, on a ledger that already has reversals. */
class ReversedEntriesMigrationTest {

    private static final String REVERSED = "00000000-0000-4000-8000-000000000001";

    @Test
    void theEntriesReversedBeforeAreListed() throws SQLException {
        try (var database = LedgerUnderTest.startDatabase()) {
            var flyway = Flyway.configure()
                    .dataSource(
                            LedgerUnderTest.url(database), LedgerUnderTest.MIGRATOR, LedgerUnderTest.MIGRATOR_PASSWORD)
                    .defaultSchema("ledger")
                    .locations("classpath:db/migration");
            flyway.target("8").load().migrate();
            try (var connection = LedgerUnderTest.connect(database, database.getUsername(), database.getPassword());
                    var statement = connection.createStatement()) {
                // No foreign keys, so that a pointer needs no entry behind it.
                statement.execute("SET session_replication_role = replica");
                // One entry reversed twice, as an earlier build allowed, and a write-off that only points at another.
                for (var row : new String[][] {
                    {"payin-reverse", REVERSED},
                    {"payin-reverse", REVERSED},
                    {"recon-writeoff", "00000000-0000-4000-8000-000000000002"}
                }) {
                    statement.execute("INSERT INTO ledger.journal_entries (id, idempotency_key, request_hash, kind,"
                            + " reverses_entry_id, effective_at) VALUES (ledger.first_uuid_of(clock_timestamp()),"
                            + " 'k', ''::bytea, '" + row[0] + "', '" + row[1] + "', now())");
                    statement.execute("SELECT pg_sleep(0.01)");
                }
            }

            flyway.target("latest").load().migrate();

            try (var connection = LedgerUnderTest.connect(database, database.getUsername(), database.getPassword());
                    var statement = connection.createStatement()) {
                try (var result = statement.executeQuery("SELECT entry_id FROM ledger.reversed_entries")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).isEqualTo(REVERSED);
                    assertThat(result.next()).isFalse();
                }
                try (var result = statement.executeQuery("SELECT relforcerowsecurity FROM pg_class"
                        + " WHERE oid = 'ledger.journal_entries'::regclass")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isTrue();
                }
            }
        }
    }
}
