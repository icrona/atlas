package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.BANK;
import static dev.atlas.ledger.domain.Fixtures.SELLER;
import static dev.atlas.ledger.domain.Fixtures.SHOP;
import static dev.atlas.ledger.domain.Fixtures.bank;
import static dev.atlas.ledger.domain.Fixtures.credit;
import static dev.atlas.ledger.domain.Fixtures.debit;
import static dev.atlas.ledger.domain.Fixtures.seller;
import static dev.atlas.ledger.domain.Fixtures.sgd;
import static dev.atlas.ledger.domain.Fixtures.suspense;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AccountTest {

    @Test
    void needsEveryPart() {
        var balance = sgd(0);

        assertThatThrownBy(() -> new Account(null, AccountType.SUSPENSE, balance))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Account(BANK, null, balance)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Account(BANK, AccountType.SUSPENSE, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Account(BANK, AccountType.SUSPENSE, balance, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Owner.of(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void anOwnerThatWasNotLoadedIsUnknownAndNotThePlatform() {
        assertThat(new Account(BANK, AccountType.SUSPENSE, sgd(0)).owner()).isEqualTo(Owner.UNKNOWN);
    }

    // The chart of accounts: type, normal side, may go below zero, platform, marketplace.
    @ParameterizedTest
    @CsvSource({
        "BANK_SAFEGUARDING,  DEBIT,  true,  true,  false",
        "SELLER_PENDING,     CREDIT, false, false, true",
        "SELLER_AVAILABLE,   CREDIT, false, false, true",
        "MARKETPLACE_FEES,   CREDIT, false, false, true",
        "PAYOUTS_IN_TRANSIT, CREDIT, false, false, true",
        "REFUNDS_IN_TRANSIT, CREDIT, false, true,  true",
        "SUSPENSE,           CREDIT, true,  true,  false",
    })
    void followsTheChartOfAccounts(AccountType type, Side side, boolean negative, boolean platform, boolean shop) {
        assertThat(type.normalSide()).isEqualTo(side);
        assertThat(type.mayGoNegative()).isEqualTo(negative);
        assertThat(type.mayBeOwnedByThePlatform()).isEqualTo(platform);
        assertThat(type.mayBeOwnedByAMarketplace()).isEqualTo(shop);
        assertThat(new Account(BANK, type, sgd(-1)).breaksLimit()).isEqualTo(!negative);
        assertThat(new Account(BANK, type, sgd(0)).breaksLimit()).isFalse();
    }

    @Test
    void refusesAnOwnerTheTypeCannotHave() {
        assertThatThrownBy(() -> new Account(BANK, AccountType.SELLER_PENDING, sgd(0), Owner.PLATFORM))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Account(BANK, AccountType.BANK_SAFEGUARDING, sgd(0), Owner.of(SHOP)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPostingOnTheNormalSideRaisesTheBalance() {
        assertThat(bank(100).apply(debit(BANK, 30)).balance()).isEqualTo(sgd(130));
        assertThat(bank(100).apply(credit(BANK, 30)).balance()).isEqualTo(sgd(70));
        assertThat(seller(100).apply(credit(SELLER, 30)).balance()).isEqualTo(sgd(130));
        assertThat(seller(100).apply(debit(SELLER, 30))).isEqualTo(seller(70));
        assertThat(suspense(0).apply(debit(suspense(0).id(), 1)).breaksLimit()).isFalse();
    }

    @Test
    void refusesAPostingThatIsNotItsOwn() {
        assertThatThrownBy(() -> bank(0).apply(debit(SELLER, 1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bank(0).apply(new Posting(BANK, Side.DEBIT, Money.of(1, "USD"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bank(0).withBalance(Money.of(1, "USD"))).isInstanceOf(IllegalArgumentException.class);
    }
}
