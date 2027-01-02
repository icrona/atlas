package dev.atlas.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.ledger.application.port.out.SchemaVersion;
import java.util.ArrayList;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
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

    @Test
    void logsWhyOnceUntilItHasBeenReadyAgain() {
        var version = new AtomicInteger(1);
        var cause = new IllegalStateException("no connection");
        var readiness = started(() -> {
            if (version.get() == 0) {
                throw cause;
            }
            return OptionalInt.of(version.get());
        });
        var records = new ArrayList<LogRecord>();
        var logger = Logger.getLogger(Readiness.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                records.add(entry);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(handler);
        try {
            readiness.isReady();
            readiness.isReady();
            version.set(2);
            readiness.isReady();
            version.set(0);
            readiness.isReady();
            readiness.isReady();
        } finally {
            logger.removeHandler(handler);
        }

        assertThat(records).extracting(LogRecord::getLevel).containsExactly(Level.WARNING, Level.WARNING);
        assertThat(records.get(0).getMessage()).contains("schema version is 1");
        assertThat(records.get(1).getThrown()).isSameAs(cause);
    }

    private static Readiness started(SchemaVersion schemaVersion) {
        var readiness = new Readiness(schemaVersion, 2);
        readiness.started();
        return readiness;
    }
}
