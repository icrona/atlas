package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.application.ListedAccount;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.TrialBalance;
import java.util.Currency;
import java.util.List;
import java.util.Optional;

/** Outbound port: where accounts are kept. */
public interface AccountRepository {

    Optional<Account> findById(AccountId id);

    /**
     * At most {@code limit} accounts with an id above {@code after}, in id order, with their owners. They are read in
     * one statement.
     */
    List<ListedAccount> findPage(
            Optional<String> ownerRef, Optional<AccountType> type, Optional<AccountId> after, int limit);

    /**
     * Locks the accounts until the transaction ends, in the order given, which is ascending id order. Returns those that
     * exist, with their owners, in that order.
     */
    List<Account> lock(List<AccountId> ids);

    /** Writes the new balance of each account, raises its version and makes the entry its last one. */
    void updateBalances(List<Account> accounts, EntryId entryId);

    /** The balances of one currency added up by normal side, as of one moment. */
    TrialBalance trialBalance(Currency currency);

    /** Holds the key until the transaction ends. Another call for the key waits here. */
    void lockOpeningKey(IdempotencyKey key);

    Optional<OpenedAccount> findByKey(IdempotencyKey key);

    void insert(AccountId id, IdempotencyKey key, AccountOpening opening);

    /** A write that changes nothing, so that the commit of a repeat waits like any other. */
    void confirm(AccountId id);
}
