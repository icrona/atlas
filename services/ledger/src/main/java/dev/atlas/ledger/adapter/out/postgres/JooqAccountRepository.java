package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.ACCOUNTS;

import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Money;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

public final class JooqAccountRepository implements AccountRepository {

    private final DSLContext sql;

    public JooqAccountRepository(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public Optional<Account> findById(AccountId id) {
        try {
            return sql.select(ACCOUNTS.TYPE, ACCOUNTS.BALANCE_MINOR, ACCOUNTS.CURRENCY)
                    .from(ACCOUNTS)
                    .where(ACCOUNTS.ID.eq(id.value()))
                    .fetchOptional(row ->
                            new Account(id, AccountType.valueOf(row.value1()), Money.of(row.value2(), row.value3())));
        } catch (DataAccessException e) {
            if (isUnreachable(e)) {
                throw new LedgerStoreUnavailableException(e);
            }
            throw e;
        }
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
