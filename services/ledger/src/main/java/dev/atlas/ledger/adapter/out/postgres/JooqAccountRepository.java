package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.ACCOUNTS;

import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.OpenedAccount;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.Money;
import java.util.Currency;
import java.util.Objects;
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

    @Override
    public void lockOpeningKey(IdempotencyKey key) {
        JooqKeyLocks.lock(sql, "ledger.account:", key);
    }

    @Override
    public Optional<OpenedAccount> findByKey(IdempotencyKey key) {
        return sql.select(ACCOUNTS.ID, ACCOUNTS.MARKETPLACE_ID, ACCOUNTS.TYPE, ACCOUNTS.OWNER_REF, ACCOUNTS.CURRENCY)
                .from(ACCOUNTS)
                .where(ACCOUNTS.IDEMPOTENCY_KEY.eq(key.value()))
                .fetchOptional(row -> new OpenedAccount(
                        new AccountId(row.value1()),
                        new AccountOpening(
                                Optional.ofNullable(row.value2()).map(MarketplaceId::new),
                                AccountType.valueOf(row.value3()),
                                Objects.requireNonNullElse(row.value4(), ""),
                                Currency.getInstance(row.value5()))));
    }

    @Override
    public void insert(AccountId id, IdempotencyKey key, AccountOpening opening) {
        var type = opening.type();
        sql.insertInto(ACCOUNTS)
                .set(ACCOUNTS.ID, id.value())
                .set(
                        ACCOUNTS.MARKETPLACE_ID,
                        opening.marketplaceId().map(MarketplaceId::value).orElse(null))
                .set(ACCOUNTS.TYPE, type.name())
                .set(ACCOUNTS.OWNER_REF, opening.ownerRef().isEmpty() ? null : opening.ownerRef())
                .set(ACCOUNTS.CURRENCY, opening.currency().getCurrencyCode())
                .set(ACCOUNTS.NORMAL_SIDE, type.normalSide().name())
                .set(ACCOUNTS.ALLOW_NEGATIVE, type.mayGoNegative())
                .set(ACCOUNTS.IDEMPOTENCY_KEY, key.value())
                .execute();
    }

    @Override
    public void confirm(AccountId id) {
        // The platform role may update the balance and the version only. Setting a column to itself is still a write.
        sql.update(ACCOUNTS)
                .set(ACCOUNTS.VERSION, ACCOUNTS.VERSION)
                .where(ACCOUNTS.ID.eq(id.value()))
                .execute();
    }
}
