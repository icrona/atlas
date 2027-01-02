package dev.atlas.payments.adapter.in.scheduler;

import dev.atlas.payments.application.Job;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;

/**
 * What the jobs measure, through the OpenTelemetry API: the Java agent exports it. The instruments have no unit, so the
 * names in Prometheus are the names here, and counters get {@code _total}.
 */
public final class JobMetrics {

    private static final AttributeKey<String> JOB = AttributeKey.stringKey("job");

    private final LongCounter leaderChanges;

    public JobMetrics(Meter meter) {
        leaderChanges = meter.counterBuilder("atlas_leader_lock_changes")
                .setDescription("Times this instance took or lost the lead of a job")
                .build();
    }

    public void leaderChanged(Job job) {
        leaderChanges.add(1, Attributes.of(JOB, job.label()));
    }
}
