package dev.atlas.ledger.adapter.out.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.ledger.application.KeyTakenException;
import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.MissingPartitionException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseConditionsTest {

    @ParameterizedTest
    @ValueSource(strings = {"55P03", "40P01", "40001", "57014"})
    void aLockOrStatementThatGaveUpIsBusy(String state) {
        assertThat(translate("ERROR", state)).isInstanceOf(LedgerBusyException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"08006", "08001", "57P01", "57P03"})
    void aLostOrStoppingServerIsUnavailable(String state) {
        assertThat(translate("ERROR", state)).isInstanceOf(LedgerStoreUnavailableException.class);
    }

    @Test
    void aPoolWithNoFreeConnectionIsUnavailable() {
        var timeout = new SQLTransientConnectionException("Connection is not available");

        assertThat(JooqTransactions.translate(new DataAccessException("x", timeout)))
                .isInstanceOf(LedgerStoreUnavailableException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"entry_answers_pkey", "accounts_idempotency_key_key"})
    void aSecondRowForAnIdempotencyKeyMeansTheKeyIsTaken(String constraint) {
        var message = "ERROR: duplicate key value violates unique constraint \"" + constraint + "\"";

        assertThat(translate(message, "23505")).isInstanceOf(KeyTakenException.class);
    }

    @Test
    void anyOtherDuplicateStaysADefect() {
        var message = "ERROR: duplicate key value violates unique constraint \"journal_entries_pkey\"";

        assertThat(translate(message, "23505")).isInstanceOf(DataAccessException.class);
    }

    @Test
    void aMissingPartitionIsToldApartFromOtherCheckViolations() {
        assertThat(translate("ERROR: no partition of relation \"journal_entries\" found for row", "23514"))
                .isInstanceOf(MissingPartitionException.class);
        assertThat(translate("ERROR: violates check constraint \"accounts_balance_limit\"", "23514"))
                .isInstanceOf(DataAccessException.class);
    }

    private static RuntimeException translate(String message, String state) {
        return JooqTransactions.translate(new DataAccessException("x", new SQLException(message, state)));
    }
}
