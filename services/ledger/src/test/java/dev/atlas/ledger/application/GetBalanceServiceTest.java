package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.OpenedAccount;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.Money;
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
                return work.apply(() -> new AccountsOf(found));
            }
        };
    }

    private record AccountsOf(Optional<Account> found) implements AccountRepository {
        @Override
        public Optional<Account> findById(AccountId id) {
            return found;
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
