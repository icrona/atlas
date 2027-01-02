package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.AnswerStore;
import dev.atlas.ledger.application.port.out.BankMovementRepository;
import dev.atlas.ledger.application.port.out.JournalStore;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.OpenedAccount;
import dev.atlas.ledger.application.port.out.Outbox;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.Money;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class GetBalanceServiceTest {

    private static final AccountId ID = AccountId.parse("00000000-0000-7000-8000-000000000001");

    @Test
    void returnsTheAccountWithItsBalance() {
        var account = new Account(ID, AccountType.BANK_SAFEGUARDING, Money.of(250, "SGD"));
        var useCase = new GetBalanceService(accounts(Optional.of(account)));

        assertThat(useCase.getBalance(ID)).isEqualTo(account);
    }

    @Test
    void refusesAnUnknownAccount() {
        var useCase = new GetBalanceService(accounts(Optional.empty()));

        assertThatThrownBy(() -> useCase.getBalance(ID)).isInstanceOf(UnknownAccountException.class);
    }

    private static PlatformUnitOfWork accounts(Optional<Account> found) {
        return new PlatformUnitOfWork() {
            @Override
            public <T> T execute(Function<LedgerSession, T> work) {
                return work.apply(new SessionOf(new AccountsOf(found)));
            }
        };
    }

    private record SessionOf(AccountRepository accounts) implements LedgerSession {
        @Override
        public AnswerStore answers() {
            throw new UnsupportedOperationException();
        }

        @Override
        public JournalStore journal() {
            throw new UnsupportedOperationException();
        }

        @Override
        public BankMovementRepository bankMovements() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Outbox outbox() {
            throw new UnsupportedOperationException();
        }
    }

    private record AccountsOf(Optional<Account> found) implements AccountRepository {
        @Override
        public Optional<Account> findById(AccountId id) {
            return found;
        }

        @Override
        public List<Account> lock(List<AccountId> ids) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void updateBalances(List<Account> accounts) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void lockOpeningKey(IdempotencyKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<OpenedAccount> findByKey(IdempotencyKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insert(AccountId id, IdempotencyKey key, AccountOpening opening) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void confirm(AccountId id) {
            throw new UnsupportedOperationException();
        }
    }
}
