package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.ACCOUNTS;

import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Money;
import java.util.Optional;
import org.jooq.DSLContext;

/** Lives for one transaction: a unit of work makes it. */
final class JooqAccountRepository implements AccountRepository {

    private final DSLContext sql;

    JooqAccountRepository(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public Optional<Account> findById(AccountId id) {
        return sql.select(ACCOUNTS.TYPE, ACCOUNTS.BALANCE_MINOR, ACCOUNTS.CURRENCY)
                .from(ACCOUNTS)
                .where(ACCOUNTS.ID.eq(id.value()))
                .fetchOptional(row ->
                        new Account(id, AccountType.valueOf(row.value1()), Money.of(row.value2(), row.value3())));
    }
}
