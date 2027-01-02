package dev.atlas.payments.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class IdentifierTest {

    private static final String TEXT = "0197b3a2-7c41-7e0a-9f3b-1a2b3c4d5e6f";

    @Test
    void slice4_anIdReadFromTextIsThatId() {
        var uuid = UUID.fromString(TEXT);

        assertThat(MarketplaceId.parse(TEXT)).isEqualTo(new MarketplaceId(uuid)).hasToString(TEXT);
        assertThat(SellerId.parse(TEXT)).isEqualTo(new SellerId(uuid)).hasToString(TEXT);
        assertThat(AccountId.parse(TEXT)).isEqualTo(new AccountId(uuid)).hasToString(TEXT);
    }

    // UUID.fromString would take the shortened form.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "1-1-1-1-1", "0197b3a27c417e0a9f3b1a2b3c4d5e6f"})
    void slice4_anythingButTheCanonicalFormIsRefused(String text) {
        assertThatThrownBy(() -> MarketplaceId.parse(text))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A marketplace id is a UUID");
        assertThatThrownBy(() -> SellerId.parse(text)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountId.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }
}
