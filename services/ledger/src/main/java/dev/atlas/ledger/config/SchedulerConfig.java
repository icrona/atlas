package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.adapter.in.scheduler.JobMetrics;
import dev.atlas.ledger.adapter.in.scheduler.JobScheduler;
import dev.atlas.ledger.adapter.in.scheduler.LeaderJob;
import dev.atlas.ledger.adapter.in.scheduler.PartitionUpkeep;
import dev.atlas.ledger.adapter.in.scheduler.TrialBalanceCheck;
import dev.atlas.ledger.adapter.out.postgres.PostgresLeaderLocks;
import dev.atlas.ledger.application.EnsureJournalPartitions;
import dev.atlas.ledger.application.GetTrialBalance;
import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.JournalPartitionsService;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;

/** The leader-only jobs: the trial balance and the journal's partitions. */
@Configuration(proxyBeanMethods = false)
class SchedulerConfig {

    /** The current month and this many after it, as the first migration made them (brief M2, "Partitions"). */
    private static final int MONTHS_AHEAD = 2;

    @Bean(destroyMethod = "close")
    PostgresLeaderLocks leaderLocks(Environment environment) {
        return new PostgresLeaderLocks(
                require(environment, "LEDGER_DB_URL"),
                require(environment, "LEDGER_DB_USER"),
                require(environment, "LEDGER_DB_PASSWORD"),
                // One session for both jobs, named after them and the instance.
                "ledger:" + Job.TRIAL_BALANCE.label() + "," + Job.JOURNAL_PARTITIONS.label() + ":"
                        + InstanceName.get());
    }

    @Bean
    Leadership leadership(PostgresLeaderLocks locks) {
        return new Leadership(locks);
    }

    @Bean
    EnsureJournalPartitions ensureJournalPartitions(PlatformUnitOfWork units) {
        return new JournalPartitionsService(units, MONTHS_AHEAD);
    }

    @Bean
    JobMetrics jobMetrics(ObjectProvider<OpenTelemetry> telemetry) {
        // The Java agent, when it is attached, answers for the global instance.
        return new JobMetrics(telemetry.getIfAvailable(GlobalOpenTelemetry::get).getMeter("dev.atlas.ledger"));
    }

    @Bean(destroyMethod = "close")
    JobScheduler jobScheduler(
            Environment environment,
            Leadership leadership,
            JobMetrics metrics,
            GetTrialBalance trialBalance,
            EnsureJournalPartitions partitions) {
        var trialBalanceInterval = positive(
                "LEDGER_TRIAL_BALANCE_INTERVAL",
                environment.getProperty("LEDGER_TRIAL_BALANCE_INTERVAL", Duration.class, Duration.ofSeconds(60)));
        var partitionInterval = positive(
                "LEDGER_PARTITION_INTERVAL",
                environment.getProperty("LEDGER_PARTITION_INTERVAL", Duration.class, Duration.ofHours(1)));
        var retry = positive(
                "LEDGER_LEADER_RETRY_INTERVAL",
                environment.getProperty("LEDGER_LEADER_RETRY_INTERVAL", Duration.class, Duration.ofSeconds(5)));
        // One tick serves both: asking for the lead and running what is due.
        var tick = Stream.of(retry, trialBalanceInterval, partitionInterval)
                .min(Duration::compareTo)
                .orElseThrow();
        return new JobScheduler(
                List.of(
                        new LeaderJob(
                                Job.TRIAL_BALANCE,
                                trialBalanceInterval,
                                retry,
                                tick,
                                leadership,
                                new TrialBalanceCheck(trialBalance, metrics, Clock.systemUTC()),
                                metrics),
                        new LeaderJob(
                                Job.JOURNAL_PARTITIONS,
                                partitionInterval,
                                retry,
                                tick,
                                leadership,
                                new PartitionUpkeep(partitions, metrics),
                                metrics)),
                tick,
                leadership);
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> startJobs(JobScheduler jobs) {
        return event -> jobs.start();
    }

    // Before the pools and the gRPC server stop: a stopping instance takes no new work and gives up its locks.
    @Bean
    ApplicationListener<ContextClosedEvent> stopJobs(JobScheduler jobs) {
        return event -> jobs.close();
    }

    private static Duration positive(String name, Duration value) {
        if (!value.isPositive()) {
            throw new IllegalStateException(name + " must be above zero");
        }
        return value;
    }
}
