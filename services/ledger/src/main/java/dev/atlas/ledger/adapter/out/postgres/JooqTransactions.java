package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.LedgerSession;
import java.sql.SQLException;
import java.sql.SQLTransientException;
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
            if (isUnreachable(e)) {
                throw new LedgerStoreUnavailableException(e);
            }
            throw e;
        }
    }

    private static LedgerSession session(DSLContext sql) {
        var accounts = new JooqAccountRepository(sql);
        return new LedgerSession() {
            @Override
            public AccountRepository accounts() {
                return accounts;
            }
        };
    }

    // Class 08 is a connection failure, class 57 a server that is stopping or cancelled the statement.
    private static boolean isUnreachable(DataAccessException e) {
        var cause = e.getCause(SQLException.class);
        if (cause == null) {
            return false;
        }
        var state = cause.getSQLState();
        return cause instanceof SQLTransientException
                || (state != null && (state.startsWith("08") || state.startsWith("57")));
    }
}
