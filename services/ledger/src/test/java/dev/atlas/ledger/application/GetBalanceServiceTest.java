package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Money;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class GetBalanceServiceTest {

    private static final AccountId ID = AccountId.parse("00000000-0000-7000-8000-000000000001");

    @Test
    void returnsTheAccountWithItsBalance() {
        var account = new Account(ID, AccountType.BANK_SAFEGUARDING, Money.of(250, "SGD"));
        var useCase = new GetBalanceService(id -> Optional.of(account));

        assertThat(useCase.getBalance(ID)).isEqualTo(account);
    }

    @Test
    void refusesAnUnknownAccount() {
        var useCase = new GetBalanceService(id -> Optional.empty());

        assertThatThrownBy(() -> useCase.getBalance(ID)).isInstanceOf(UnknownAccountException.class);
    }
}
