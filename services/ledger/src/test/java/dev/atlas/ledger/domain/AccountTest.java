package dev.atlas.ledger.domain;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class AccountTest {

    @Test
    void needsAnIdATypeAndABalance() {
        var id = AccountId.parse("00000000-0000-7000-8000-000000000001");
        var balance = Money.of(0, "SGD");

        assertThatThrownBy(() -> new Account(null, AccountType.SUSPENSE, balance))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Account(id, null, balance)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Account(id, AccountType.SUSPENSE, null)).isInstanceOf(NullPointerException.class);
    }
}
