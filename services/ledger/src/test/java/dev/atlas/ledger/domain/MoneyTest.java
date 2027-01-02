package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.sgd;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void holdsMinorUnitsAndACurrency() {
        var money = Money.of(Long.MAX_VALUE, "SGD");

        assertThat(money.amountMinor()).isEqualTo(Long.MAX_VALUE);
        assertThat(money.currency()).isEqualTo(Currency.getInstance("SGD"));
    }

    @Test
    void equalAmountsInDifferentCurrenciesAreDifferentMoney() {
        assertThat(Money.of(100, "SGD")).isEqualTo(Money.of(100, "SGD")).isNotEqualTo(Money.of(100, "USD"));
    }

    @Test
    void refusesAnUnknownOrMissingCurrency() {
        assertThatThrownBy(() -> Money.of(1, "ZZZ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Money(1, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void addsAndSubtractsExactly() {
        assertThat(sgd(5).plus(sgd(3))).isEqualTo(sgd(8));
        assertThat(sgd(5).minus(sgd(8))).isEqualTo(sgd(-3));
        assertThat(Money.zero(Currency.getInstance("SGD"))).isEqualTo(sgd(0));
    }

    @Test
    void neverWrapsAroundOrMixesCurrencies() {
        assertThatThrownBy(() -> sgd(Long.MAX_VALUE).plus(sgd(1))).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> sgd(Long.MIN_VALUE).minus(sgd(1))).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> sgd(1).plus(Money.of(1, "USD"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sgd(1).minus(Money.of(1, "USD"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void knowsItsSign() {
        assertThat(sgd(1).isPositive()).isTrue();
        assertThat(sgd(0).isPositive()).isFalse();
        assertThat(sgd(-1).isPositive()).isFalse();
        assertThat(sgd(-1).isNegative()).isTrue();
        assertThat(sgd(0).isNegative()).isFalse();
        assertThat(sgd(1).isNegative()).isFalse();
    }
}
