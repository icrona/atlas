package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.ACCOUNTS;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.sum;
import static org.jooq.impl.DSL.val;
import static org.jooq.impl.DSL.values;

import dev.atlas.ledger.application.ListedAccount;
import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.OpenedAccount;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.Money;
import dev.atlas.ledger.domain.Owner;
import dev.atlas.ledger.domain.Side;
import dev.atlas.ledger.domain.TrialBalance;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.ResultQuery;
import org.jooq.Row2;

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
    public List<ListedAccount> findPage(
            Optional<String> ownerRef, Optional<AccountType> type, Optional<AccountId> after, int limit) {
        var wanted = noCondition();
        if (ownerRef.isPresent()) {
            wanted = wanted.and(ACCOUNTS.OWNER_REF.eq(ownerRef.get()));
        }
        if (type.isPresent()) {
            wanted = wanted.and(ACCOUNTS.TYPE.eq(type.get().name()));
        }
        if (after.isPresent()) {
            wanted = wanted.and(ACCOUNTS.ID.gt(after.get().value()));
        }
        return sql.select(
                        ACCOUNTS.ID,
                        ACCOUNTS.MARKETPLACE_ID,
                        ACCOUNTS.TYPE,
                        ACCOUNTS.BALANCE_MINOR,
                        ACCOUNTS.CURRENCY,
                        ACCOUNTS.OWNER_REF)
                .from(ACCOUNTS)
                .where(wanted)
                .orderBy(ACCOUNTS.ID)
                .limit(limit)
                .fetch(row -> new ListedAccount(
                        new Account(
                                new AccountId(row.value1()),
                                AccountType.valueOf(row.value3()),
                                Money.of(row.value4(), row.value5()),
                                row.value2() == null ? Owner.PLATFORM : Owner.of(new MarketplaceId(row.value2()))),
                        Objects.requireNonNullElse(row.value6(), "")));
    }

    @Override
    public LockedAccounts lock(List<AccountId> ids) {
        // One statement: PostgreSQL sorts first and then locks, so the rows are locked in ascending id order.
        var locked = sql.select(
                        ACCOUNTS.ID,
                        ACCOUNTS.MARKETPLACE_ID,
                        ACCOUNTS.TYPE,
                        ACCOUNTS.BALANCE_MINOR,
                        ACCOUNTS.CURRENCY,
                        ACCOUNTS.LAST_ENTRY_ID)
                .from(ACCOUNTS)
                .where(ACCOUNTS.ID.in(ids.stream().map(AccountId::value).toList()))
                .orderBy(ACCOUNTS.ID)
                .forUpdate()
                .asTable("locked");
        // The clock is read outside the subquery, which locks. PostgreSQL does not merge a locking subquery into the
        // query around it, so each row is read here after its lock is granted, and the last reading after all of them.
        // In the select list of the locking query itself, the clock would be read before the wait when the holder left
        // the row unchanged. Only when the holder changed it does the re-check evaluate that list again, after the
        // wait. PostingLockTest pins this.
        var rows = sql.select(locked.asterisk(), field("clock_timestamp()", OffsetDateTime.class))
                .from(locked)
                .fetch();
        var accounts = rows.map(row -> new Account(
                new AccountId(row.get(ACCOUNTS.ID.getName(), UUID.class)),
                AccountType.valueOf(row.get(ACCOUNTS.TYPE.getName(), String.class)),
                Money.of(
                        row.get(ACCOUNTS.BALANCE_MINOR.getName(), Long.class),
                        row.get(ACCOUNTS.CURRENCY.getName(), String.class)),
                Optional.ofNullable(row.get(ACCOUNTS.MARKETPLACE_ID.getName(), UUID.class))
                        .map(marketplace -> Owner.of(new MarketplaceId(marketplace)))
                        .orElse(Owner.PLATFORM),
                Optional.ofNullable(row.get(ACCOUNTS.LAST_ENTRY_ID.getName(), UUID.class))
                        .map(EntryId::new)));
        var lockedAt = rows.isEmpty()
                ? Optional.<Instant>empty()
                : Optional.of(rows.getLast()
                        .get(rows.fieldsRow().size() - 1, OffsetDateTime.class)
                        .toInstant());
        return new LockedAccounts(accounts, lockedAt);
    }

    /** The update of all the balances at once, returning the id of each account it changed. */
    @SuppressWarnings("unchecked") // An array of a generic type, which values() takes.
    static ResultQuery<Record1<UUID>> updateBalances(DSLContext sql, List<Account> accounts, EntryId entryId) {
        var changes = values(accounts.stream()
                        .map(account -> row(
                                val(account.id().value(), ACCOUNTS.ID),
                                val(account.balance().amountMinor(), ACCOUNTS.BALANCE_MINOR)))
                        .toArray(Row2[]::new))
                .as("change", "id", "balance_minor");
        return sql.update(ACCOUNTS)
                .set(ACCOUNTS.BALANCE_MINOR, changes.field("balance_minor", Long.class))
                .set(ACCOUNTS.VERSION, ACCOUNTS.VERSION.plus(1))
                .set(ACCOUNTS.LAST_ENTRY_ID, entryId.value())
                .from(changes)
                .where(ACCOUNTS.ID.eq(changes.field("id", UUID.class)))
                .returningResult(ACCOUNTS.ID);
    }

    @Override
    public TrialBalance trialBalance(Currency currency) {
        // One statement, so one snapshot: a posting is counted on both sides or on neither.
        var total = sum(ACCOUNTS.BALANCE_MINOR);
        var bySide = sql.select(ACCOUNTS.NORMAL_SIDE, total)
                .from(ACCOUNTS)
                .where(ACCOUNTS.CURRENCY.eq(currency.getCurrencyCode()))
                .groupBy(ACCOUNTS.NORMAL_SIDE)
                .fetchMap(ACCOUNTS.NORMAL_SIDE, total);
        return new TrialBalance(
                total(bySide.get(Side.DEBIT.name()), currency), total(bySide.get(Side.CREDIT.name()), currency));
    }

    // A sum of BIGINT is a NUMERIC, and one that does not fit is a fault, not a figure to cut.
    private static Money total(BigDecimal sum, Currency currency) {
        return new Money(sum == null ? 0 : sum.longValueExact(), currency);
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
