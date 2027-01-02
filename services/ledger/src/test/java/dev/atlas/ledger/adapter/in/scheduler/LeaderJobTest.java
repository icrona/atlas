package dev.atlas.ledger.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.ledger.application.port.out.LeaderLocks;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LeaderJobTest {

    private static final LeaderLocks ALWAYS_LEADS = new LeaderLocks() {
        @Override
        public boolean tryHold(Job job) {
            return true;
        }

        @Override
        public void releaseAll() {}
    };

    @Test
    void aFailedRunIsTriedAgainSoonWithAGrowingWaitUpToAMinute() {
        var seconds = new AtomicLong();
        var failing = new AtomicBoolean(true);
        var runs = new ArrayList<Long>();
        var job = new LeaderJob(
                Job.JOURNAL_PARTITIONS,
                Duration.ofHours(1),
                Duration.ofSeconds(5),
                Duration.ofSeconds(1),
                new Leadership(ALWAYS_LEADS),
                () -> {
                    runs.add(seconds.get());
                    if (failing.get()) {
                        throw new IllegalStateException("no lock");
                    }
                },
                new JobMetrics(OpenTelemetry.noop().getMeter("test")),
                () -> Duration.ofSeconds(seconds.get()).toNanos());

        for (; seconds.get() <= 200; seconds.incrementAndGet()) {
            job.tick();
        }
        assertThat(runs).containsExactly(0L, 5L, 15L, 35L, 75L, 135L, 195L);

        // The first success brings the interval back, and the next failure starts from the short wait.
        failing.set(false);
        for (; seconds.get() <= 255 + 3600; seconds.incrementAndGet()) {
            job.tick();
        }
        assertThat(runs).endsWith(195L, 255L, 3855L);
    }
}
