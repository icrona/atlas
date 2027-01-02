package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

class ReadinessTest {

    @Test
    void isReadyAtOrAboveTheLowestSchemaVersion() {
        assertThat(started(() -> OptionalInt.of(2)).isReady()).isTrue();
        assertThat(started(() -> OptionalInt.of(3)).isReady()).isTrue();
    }

    @Test
    void isNotReadyBelowTheLowestSchemaVersion() {
        assertThat(started(() -> OptionalInt.of(1)).isReady()).isFalse();
        assertThat(started(OptionalInt::empty).isReady()).isFalse();
    }

    @Test
    void isNotReadyWhenTheDatabaseCannotBeAsked() {
        var readiness = started(() -> {
            throw new IllegalStateException("no connection");
        });

        assertThat(readiness.isReady()).isFalse();
    }

    @Test
    void isNotReadyBeforeItStartsOrOnceItStops() {
        var readiness = new Readiness(() -> OptionalInt.of(2), 2);
        assertThat(readiness.isReady()).isFalse();

        readiness.started();
        readiness.stopping();

        assertThat(readiness.isReady()).isFalse();
    }

    private static Readiness started(SchemaVersion schemaVersion) {
        var readiness = new Readiness(schemaVersion, 2);
        readiness.started();
        return readiness;
    }
}
