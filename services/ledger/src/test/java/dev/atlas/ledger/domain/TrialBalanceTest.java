package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.available;
import static dev.atlas.ledger.domain.Fixtures.bank;
import static dev.atlas.ledger.domain.Fixtures.seller;
import static dev.atlas.ledger.domain.Fixtures.sgd;
import static dev.atlas.ledger.domain.Fixtures.suspense;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import java.util.List;
import org.junit.jupiter.api.Test;

class TrialBalanceTest {

    private static final Currency SGD = Currency.getInstance("SGD");

    @Test
    void isBalancedWhenTheBankEqualsTheSumOfTheOthers() {
        var trial = TrialBalance.of(SGD, List.of(bank(60), seller(50), available(30), suspense(-20)));

        assertThat(trial).isEqualTo(new TrialBalance(sgd(60), sgd(60)));
        assertThat(trial.difference()).isEqualTo(sgd(0));
        assertThat(trial.isBalanced()).isTrue();
    }

    @Test
    void showsTheDifferenceDebitsMinusCredits() {
        var trial = TrialBalance.of(SGD, List.of(bank(60), seller(70)));

        assertThat(trial.difference()).isEqualTo(sgd(-10));
        assertThat(trial.isBalanced()).isFalse();
    }

    @Test
    void isBalancedWhenThereIsNoAccount() {
        assertThat(TrialBalance.of(SGD, List.of()).isBalanced()).isTrue();
    }

    @Test
    void addsBeyondARangeAndBackWithoutError() {
        var accounts = List.of(seller(Long.MAX_VALUE), available(Long.MAX_VALUE), suspense(-Long.MAX_VALUE));

        assertThat(TrialBalance.of(SGD, accounts).totalCredits()).isEqualTo(sgd(Long.MAX_VALUE));
    }

    @Test
    void failsRatherThanWrapsOrMixesCurrencies() {
        var tooMuch = List.of(seller(Long.MAX_VALUE), available(1));

        assertThatThrownBy(() -> TrialBalance.of(SGD, tooMuch)).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> TrialBalance.of(Currency.getInstance("USD"), List.of(bank(0))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
