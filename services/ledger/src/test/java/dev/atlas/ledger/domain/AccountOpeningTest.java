package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.SHOP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AccountOpeningTest {

    private static final Currency SGD = Currency.getInstance("SGD");

    @Test
    void aSellerAccountBelongsToAMarketplace() {
        assertThat(new AccountOpening(Optional.of(SHOP), AccountType.SELLER_PENDING, "s-1", SGD).ownerRef())
                .isEqualTo("s-1");
    }

    @Test
    void noPlatformAccountCanBeOpened() {
        for (var type : AccountType.values()) {
            assertRefused(() -> new AccountOpening(Optional.empty(), type, "", SGD));
        }
    }

    @Test
    void aMarketplaceCannotOwnAPlatformType() {
        assertRefused(() -> new AccountOpening(Optional.of(SHOP), AccountType.SUSPENSE, "", SGD));
        assertRefused(() -> new AccountOpening(Optional.of(SHOP), AccountType.BANK_SAFEGUARDING, "", SGD));
    }

    @Test
    void anotherCurrencyIsRefused() {
        assertRefused(() ->
                new AccountOpening(Optional.of(SHOP), AccountType.SELLER_PENDING, "", Currency.getInstance("IDR")));
    }

    @Test
    void anOwnerReferenceThatCannotBeStoredIsRefused() {
        assertRefused(() -> new AccountOpening(Optional.of(SHOP), AccountType.SELLER_PENDING, "a\0b", SGD));
    }

    private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable opening) {
        assertThatThrownBy(opening).isInstanceOf(InvalidEntryException.class);
    }
}
