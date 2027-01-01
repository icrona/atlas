package dev.atlas.ledger.config;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.ledger.adapter.in.ops.OpsServer;
import dev.atlas.ledger.application.Readiness;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/** Against the real operations port. No database: the schema version is given. */
class HealthCheckTest {

    @Test
    void passesOnlyWhileTheInstanceIsReady() {
        var readiness = new Readiness(() -> OptionalInt.of(1), 1);
        try (var ops = new OpsServer(0, readiness)) {
            var port = String.valueOf(ops.port());
            assertThat(HealthCheck.run(port)).isEqualTo(1);

            readiness.started();
            assertThat(HealthCheck.run(port)).isEqualTo(0);

            readiness.stopping();
            assertThat(HealthCheck.run(port)).isEqualTo(1);
        }
    }

    @Test
    void failsWhenNothingListensOrThePortIsWrong() {
        int closed;
        try (var ops = new OpsServer(0, new Readiness(() -> OptionalInt.of(1), 1))) {
            closed = ops.port();
        }
        assertThat(HealthCheck.run(String.valueOf(closed))).isEqualTo(1);
        assertThat(HealthCheck.run("not-a-port")).isEqualTo(1);
    }
}
