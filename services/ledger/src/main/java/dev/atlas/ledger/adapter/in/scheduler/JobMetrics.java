package dev.atlas.ledger.adapter.in.scheduler;

import dev.atlas.ledger.application.Job;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the jobs measure, through the OpenTelemetry API: the Java agent exports it. The instruments have no unit, so the
 * names in Prometheus are the names here, and counters get {@code _total}. A gauge with no value reports nothing, so
 * only the leader of a job reports it.
 */
public final class JobMetrics {

    private static final AttributeKey<String> CURRENCY = AttributeKey.stringKey("currency");
    private static final AttributeKey<String> JOB = AttributeKey.stringKey("job");

    private final Map<String, Long> differences = new ConcurrentHashMap<>();
    private final AtomicReference<Long> lastTrialBalance = new AtomicReference<>();
    private final AtomicReference<Long> monthsAhead = new AtomicReference<>();
    private final LongCounter leaderChanges;
    private final LongCounter skips;
    private final LongCounter failures;

    public JobMetrics(Meter meter) {
        meter.gaugeBuilder("atlas_trial_balance_difference_minor")
                .setDescription("Total debits minus total credits, in minor units. Must be zero.")
                .ofLongs()
                .buildWithCallback(measurement -> differences.forEach(
                        (currency, minor) -> measurement.record(minor, Attributes.of(CURRENCY, currency))));
        meter.gaugeBuilder("atlas_trial_balance_last_success_timestamp_seconds")
                .setDescription("When the trial balance was last computed, in seconds since 1970")
                .ofLongs()
                .buildWithCallback(measurement -> {
                    var at = lastTrialBalance.get();
                    if (at != null) {
                        measurement.record(at);
                    }
                });
        meter.gaugeBuilder("atlas_journal_partition_months_ahead")
                .setDescription("Months after the current one that have journal partitions; -1 without the current one")
                .ofLongs()
                .buildWithCallback(measurement -> {
                    var months = monthsAhead.get();
                    if (months != null) {
                        measurement.record(months);
                    }
                });
        leaderChanges = meter.counterBuilder("atlas_leader_lock_changes")
                .setDescription("Times this instance took or lost the lead of a job")
                .build();
        skips = meter.counterBuilder("atlas_scheduled_job_skipped_runs")
                .setDescription("Runs left out because no database connection was free")
                .build();
        failures = meter.counterBuilder("atlas_scheduled_job_failures")
                .setDescription("Runs that failed")
                .build();
    }

    void trialBalance(String currency, long differenceMinor, long atEpochSecond) {
        differences.put(currency, differenceMinor);
        lastTrialBalance.set(atEpochSecond);
    }

    // The time of the last run stays: the alert takes the newest of all instances.
    void trialBalanceNotMine() {
        differences.clear();
    }

    void partitionMonthsAhead(long months) {
        monthsAhead.set(months);
    }

    void partitionsNotMine() {
        monthsAhead.set(null);
    }

    /** Also for the outbox relay, which is a job with a thread of its own. */
    public void leaderChanged(Job job) {
        leaderChanges.add(1, Attributes.of(JOB, job.label()));
    }

    void skipped(Job job) {
        skips.add(1, Attributes.of(JOB, job.label()));
    }

    void failed(Job job) {
        failures.add(1, Attributes.of(JOB, job.label()));
    }
}
