package dev.atlas.payments.domain;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FeeRuleTest {

    @ParameterizedTest
    @CsvSource({"0, 0", "1, 1", "10000, 9223372036854775807"})
    void slice4_aRateUpToTheWholeAmountAndAFixedAmountFromZeroAreAccepted(int rate, long fixed) {
        assertThatCode(() -> new FeeRule(rate, fixed)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({"-1, 0, rate", "10001, 0, rate", "0, -1, fixed"})
    void slice4_anyOtherRuleIsRefused(int rate, long fixed, String named) {
        assertThatThrownBy(() -> new FeeRule(rate, fixed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(named);
    }
}
