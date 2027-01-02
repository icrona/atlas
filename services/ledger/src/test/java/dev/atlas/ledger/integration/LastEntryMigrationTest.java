package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** The migration that gives each account its last entry, on a ledger that already has entries. */
class LastEntryMigrationTest {

    private static final String EARLIER = "019b0000-0000-7000-8000-000000000001";
    private static final String LATER = "f19b0000-0000-7000-8000-000000000001";

    @Test
    void theColumnIsFilledFromThePostings() throws SQLException {
        try (var database = LedgerUnderTest.startDatabase()) {
            var flyway = Flyway.configure()
                    .dataSource(
                            LedgerUnderTest.url(database), LedgerUnderTest.MIGRATOR, LedgerUnderTest.MIGRATOR_PASSWORD)
                    .defaultSchema("ledger")
                    .locations("classpath:db/migration");
            flyway.target("5").load().migrate();
            try (var connection = LedgerUnderTest.connect(database, database.getUsername(), database.getPassword());
                    var statement = connection.createStatement()) {
                // Partitions that take any id, so that the ids need not follow today's date. No entry rows: the
                // backfill reads postings alone.
                statement.execute("SET session_replication_role = replica");
                statement.execute("DO $$ DECLARE child regclass; BEGIN FOR child IN SELECT inhrelid FROM pg_inherits"
                        + " WHERE inhparent = 'ledger.postings'::regclass LOOP"
                        + " EXECUTE format('DROP TABLE %s', child); END LOOP; END $$");
                statement.execute("CREATE TABLE ledger.postings_all PARTITION OF ledger.postings DEFAULT");
                // The greatest id is written first, and is above the sign bit.
                for (var entry : new String[] {LATER, EARLIER}) {
                    statement.execute("INSERT INTO ledger.postings (entry_id, id, account_id, side, amount_minor,"
                            + " currency) VALUES ('" + entry + "', gen_random_uuid(), '"
                            + LedgerUnderTest.BANK_SAFEGUARDING_ID + "', 'DEBIT', 1, 'SGD')");
                }
            }

            flyway.target("latest").load().migrate();

            try (var connection = LedgerUnderTest.connect(database, database.getUsername(), database.getPassword());
                    var statement = connection.createStatement()) {
                try (var result = statement.executeQuery("SELECT id, last_entry_id FROM ledger.accounts ORDER BY id")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).isEqualTo(LedgerUnderTest.BANK_SAFEGUARDING_ID);
                    assertThat(result.getString(2)).isEqualTo(LATER);
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(2)).isNull();
                }
                try (var result = statement.executeQuery("SELECT count(*) FROM pg_class WHERE oid IN"
                        + " ('ledger.accounts'::regclass, 'ledger.postings'::regclass) AND relforcerowsecurity")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getInt(1)).isEqualTo(2);
                }
            }
        }
    }
}
