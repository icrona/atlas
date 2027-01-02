package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.EntryKind.Classification.CORRECTION;
import static dev.atlas.ledger.domain.EntryKind.Classification.RECORDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EntryKindTest {

    // The table of recordings and corrections in the system design, word for word.
    @Test
    void classifiesAsTheDesignDoes() {
        assertThat(codes(RECORDING))
                .containsExactlyInAnyOrder(
                        "payin",
                        "unmatched",
                        "payout-settle",
                        "refund-settle",
                        "payout-late-settle",
                        "refund-late-settle",
                        "unmatched-debit",
                        "credit-restore",
                        "debit-restore");
        assertThat(codes(CORRECTION)).containsExactlyInAnyOrder("payin-reverse", "settle-reverse", "recon-writeoff");
        assertThat(codes(EntryKind.Classification.INTERNAL))
                .containsExactlyInAnyOrder(
                        "suspense-assign",
                        "release",
                        "refund-reserve",
                        "refund-return",
                        "payout-reserve",
                        "payout-return");
    }

    private static String[] codes(EntryKind.Classification classification) {
        return Arrays.stream(EntryKind.values())
                .filter(kind -> kind.classification() == classification)
                .map(EntryKind::code)
                .toArray(String[]::new);
    }

    @ParameterizedTest
    @EnumSource(EntryKind.class)
    void isFoundByItsCode(EntryKind kind) {
        assertThat(EntryKind.of(kind.code())).isEqualTo(kind);
    }

    @Test
    void refusesAnUnknownCode() {
        assertThatThrownBy(() -> EntryKind.of("PAYIN")).isInstanceOf(InvalidEntryException.class);
    }
}
