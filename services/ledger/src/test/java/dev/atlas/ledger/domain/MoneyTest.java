package dev.atlas.ledger.domain;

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
}
