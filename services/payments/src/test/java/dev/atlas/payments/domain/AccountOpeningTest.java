package dev.atlas.payments.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AccountOpeningTest {

    private static final MarketplaceId SHOP = MarketplaceId.parse("0190a000-0000-7000-8000-000000000001");
    private static final SellerId SELLER = SellerId.parse("0190a000-0000-7000-8000-000000000002");

    @Test
    void slice4_aMarketplaceAccountHasTheKeyOfTheBriefAndTheMarketplaceAsOwner() {
        var opening = AccountOpening.ofMarketplace(SHOP, AccountType.MARKETPLACE_FEES);

        assertThat(opening.idempotencyKey()).isEqualTo("marketplace:" + SHOP + ":MARKETPLACE_FEES");
        assertThat(opening.marketplaceId()).isEqualTo(SHOP);
        assertThat(opening.type()).isEqualTo(AccountType.MARKETPLACE_FEES);
        assertThat(opening.ownerRef()).isEqualTo(SHOP.toString());
    }

    @Test
    void slice4_aSellerAccountHasTheKeyOfTheBriefAndTheSellerAsOwner() {
        var opening = AccountOpening.ofSeller(SHOP, SELLER, AccountType.SELLER_PENDING);

        assertThat(opening.idempotencyKey()).isEqualTo("seller:" + SELLER + ":SELLER_PENDING");
        assertThat(opening.marketplaceId()).isEqualTo(SHOP);
        assertThat(opening.ownerRef()).isEqualTo(SELLER.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1-1-1-1-1", "not a uuid", "0190a000-0000-7000-8000-000000000001 "})
    void slice4_anIdThatIsNoCanonicalUuidIsRefused(String text) {
        assertThatThrownBy(() -> MarketplaceId.parse(text)).hasMessageContaining("marketplace");
        assertThatThrownBy(() -> SellerId.parse(text)).hasMessageContaining("seller");
        assertThatThrownBy(() -> AccountId.parse(text)).hasMessageContaining("account");
    }

    @Test
    void slice4_anIdIsWrittenAsItsUuid() {
        var id = UUID.randomUUID();

        assertThat(new MarketplaceId(id).toString()).isEqualTo(id.toString());
        assertThat(new SellerId(id).toString()).isEqualTo(id.toString());
        assertThat(new AccountId(id).toString()).isEqualTo(id.toString());
    }
}
