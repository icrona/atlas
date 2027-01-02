package dev.atlas.ledger.adapter.out.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class JooqSchemaVersionTest {

    @ParameterizedTest
    @CsvSource({"1,1", "12,12", "2.1,2", "3.0.4,3"})
    void readsTheMajorPartOfAVersion(String version, int major) {
        assertThat(JooqSchemaVersion.major(version)).isEqualTo(major);
    }
}
