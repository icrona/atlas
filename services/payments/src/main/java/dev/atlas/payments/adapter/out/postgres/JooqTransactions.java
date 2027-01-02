package dev.atlas.payments.adapter.out.postgres;

import dev.atlas.payments.application.PaymentsBusyException;
import dev.atlas.payments.application.PaymentsStoreUnavailableException;
import dev.atlas.payments.application.port.out.MarketplaceStore;
import dev.atlas.payments.application.port.out.OutboxStore;
import dev.atlas.payments.application.port.out.PaymentsSession;
import dev.atlas.payments.application.port.out.SellerWalletStore;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/** The transaction both units of work share. */
final class JooqTransactions {

    private JooqTransactions() {}

    static <T> T run(DSLContext pool, Consumer<DSLContext> begin, Function<PaymentsSession, T> work) {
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

    private static PaymentsSession session(DSLContext sql) {
        var marketplaces = new JooqMarketplaceStore(sql);
        var sellerWallets = new JooqSellerWalletStore(sql);
        var outbox = new JooqOutboxStore(sql);
        return new PaymentsSession() {
            @Override
            public MarketplaceStore marketplaces() {
                return marketplaces;
            }

            @Override
            public SellerWalletStore sellerWallets() {
                return sellerWallets;
            }

            @Override
            public OutboxStore outbox() {
                return outbox;
            }
        };
    }

    /** What a database condition means to a caller. */
    static RuntimeException translate(DataAccessException e) {
        var cause = e.getCause(SQLException.class);
        if (cause == null) {
            return e;
        }
        var state = cause.getSQLState();
        // A lock wait that timed out, a deadlock, a serialisation failure, a statement that was cancelled. This comes
        // first: a cancelled statement is class 57 too.
        if (state != null && List.of("55P03", "40P01", "40001", "57014").contains(state)) {
            return new PaymentsBusyException(e);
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
            return new PaymentsStoreUnavailableException(e);
        }
        return e;
    }
}
