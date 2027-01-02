package dev.atlas.ledger.adapter.out.postgres;

import static org.jooq.impl.DSL.field;

import dev.atlas.ledger.application.KeyTakenException;
import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.MissingPartitionException;
import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.AnswerStore;
import dev.atlas.ledger.application.port.out.BankMovementRepository;
import dev.atlas.ledger.application.port.out.EntryWriter;
import dev.atlas.ledger.application.port.out.JournalPartitions;
import dev.atlas.ledger.application.port.out.JournalStore;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.OutboxStore;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/** The transaction both units of work share. */
final class JooqTransactions {

    private JooqTransactions() {}

    static <T> T run(DSLContext pool, Consumer<DSLContext> begin, Function<LedgerSession, T> work) {
        try {
            return pool.transactionResult(configuration -> {
                var sql = configuration.dsl();
                begin.accept(sql);
                var result = work.apply(session(sql));
                // No statement timeout applies to COMMIT (architecture, section 7.4).
                sql.execute("SET LOCAL statement_timeout = 0");
                return result;
            });
        } catch (DataAccessException e) {
            throw translate(e);
        }
    }

    private static LedgerSession session(DSLContext sql) {
        var accounts = new JooqAccountRepository(sql);
        var answers = new JooqAnswerStore(sql);
        var journal = new JooqJournalStore(sql);
        var bankMovements = new JooqBankMovementRepository(sql);
        var entryWriter = new JooqEntryWriter(sql);
        var partitions = new JooqJournalPartitions(sql);
        var outbox = new JooqOutbox.Store(sql);
        return new LedgerSession() {
            @Override
            public Instant now() {
                // Not now(), which is the time the transaction began, before it queued for any lock.
                return sql.select(field("clock_timestamp()", OffsetDateTime.class))
                        .fetchSingle()
                        .value1()
                        .toInstant();
            }

            @Override
            public AccountRepository accounts() {
                return accounts;
            }

            @Override
            public AnswerStore answers() {
                return answers;
            }

            @Override
            public JournalStore journal() {
                return journal;
            }

            @Override
            public BankMovementRepository bankMovements() {
                return bankMovements;
            }

            @Override
            public EntryWriter entryWriter() {
                return entryWriter;
            }

            @Override
            public JournalPartitions partitions() {
                return partitions;
            }

            @Override
            public OutboxStore outbox() {
                return outbox;
            }
        };
    }

    /** What a database condition means to a caller (system design, section 3). */
    static RuntimeException translate(DataAccessException e) {
        var cause = e.getCause(SQLException.class);
        if (cause == null) {
            return e;
        }
        var state = cause.getSQLState();
        var message = String.valueOf(cause.getMessage());
        // A lock wait that timed out, a deadlock, a serialisation failure, a statement that was cancelled. This comes
        // first: a cancelled statement is class 57 too.
        if (state != null && List.of("55P03", "40P01", "40001", "57014").contains(state)) {
            return new LedgerBusyException(e);
        }
        // Only the two unique keys that stand for an idempotency key. Any other duplicate is a defect.
        if ("23505".equals(state)
                && (message.contains("\"entry_answers_pkey\"")
                        || message.contains("\"accounts_idempotency_key_key\""))) {
            return new KeyTakenException(e);
        }
        // PostgreSQL reports a row with no partition as a check violation, and only the message tells them apart.
        if ("23514".equals(state) && message.contains("no partition of relation")) {
            return new MissingPartitionException(e);
        }
        // Class 08 is a connection failure, class 57 a server that is stopping. 25P03: the server ended a session that
        // sat idle in its transaction. 25006: the transaction is read-only, as on a server that is no longer the
        // primary. 53300: the server has no connection left. An end that is not clear, at COMMIT too, is an unknown
        // outcome: the caller repeats with the same key.
        if (cause instanceof SQLTransientException
                || (state != null
                        && (state.startsWith("08")
                                || state.startsWith("57")
                                || List.of("25P03", "25006", "53300").contains(state)))) {
            return new LedgerStoreUnavailableException(e);
        }
        return e;
    }
}
