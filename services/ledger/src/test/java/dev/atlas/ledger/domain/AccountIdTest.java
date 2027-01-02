package dev.atlas.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class AccountIdTest {

    @Test
    void parsesAUuid() {
        var text = "00000000-0000-7000-8000-000000000001";

        assertThat(AccountId.parse(text)).hasToString(text);
        assertThat(MarketplaceId.parse(text)).hasToString(text);
        assertThat(EntryId.parse(text)).hasToString(text);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"1-1-1-1-1", "not-a-uuid", " 00000000-0000-7000-8000-000000000001"})
    void refusesAnythingElse(String text) {
        assertThatThrownBy(() -> AccountId.parse(text)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MarketplaceId.parse(text)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EntryId.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }

    // PostgreSQL compares the bytes as unsigned. UUID.compareTo would put "8..." and "f..." first.
    @Test
    void ordersAsTheDatabaseDoes() {
        var inOrder = Stream.of(
                        "00000000-0000-0000-0000-000000000001",
                        "00000000-0000-0000-7fff-ffffffffffff",
                        "00000000-0000-0000-8000-000000000000",
                        "7fffffff-ffff-ffff-0000-000000000000",
                        "80000000-0000-0000-0000-000000000000",
                        "ffffffff-ffff-ffff-0000-000000000000")
                .map(AccountId::parse)
                .toList();

        assertThat(inOrder.reversed().stream().sorted().toList()).isEqualTo(inOrder);
        assertThat(inOrder.getFirst())
                .isEqualByComparingTo(AccountId.parse(inOrder.getFirst().toString()));
    }
}
