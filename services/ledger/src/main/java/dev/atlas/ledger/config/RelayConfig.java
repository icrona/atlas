package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.adapter.in.scheduler.JobMetrics;
import dev.atlas.ledger.adapter.in.scheduler.JobScheduler;
import dev.atlas.ledger.adapter.out.kafka.EntryPostedEvents;
import dev.atlas.ledger.adapter.out.postgres.LedgerOutboxTable;
import dev.atlas.ledger.adapter.out.postgres.PostgresLeaderLocks;
import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.libs.outbox.OutboxRelay;
import dev.atlas.libs.outbox.RelayProducers;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** The outbox relay. It is off unless a Kafka address is configured. */
@Configuration(proxyBeanMethods = false)
@Conditional(RelayConfig.KafkaConfigured.class)
class RelayConfig {

    private static final String KAFKA = "LEDGER_KAFKA_BOOTSTRAP_SERVERS";

    static final class KafkaConfigured implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var address = context.getEnvironment().getProperty(KAFKA);
            return address != null && !address.isBlank();
        }
    }

    @Bean(destroyMethod = "close")
    OutboxRelay outboxRelay(
            Environment environment,
            PlatformUnitOfWork units,
            JobMetrics metrics,
            ObjectProvider<OpenTelemetry> telemetry) {
        var servers = require(environment, "LEDGER_KAFKA_BOOTSTRAP_SERVERS");
        // A session of its own, named after the job and the instance, so that the relay's leader can be found. It is
        // not a bean: the scheduled jobs have theirs.
        var locks = new PostgresLeaderLocks(
                require(environment, "LEDGER_DB_URL"),
                require(environment, "LEDGER_DB_USER"),
                require(environment, "LEDGER_DB_PASSWORD"),
                "ledger:" + Job.OUTBOX_RELAY.label() + ":" + instance());
        var leadership = new Leadership(locks);
        var retry = environment.getProperty("LEDGER_LEADER_RETRY_INTERVAL", Duration.class, Duration.ofSeconds(5));
        return new OutboxRelay(
                new OutboxRelay.Settings(EntryPostedEvents.TOPIC, retry, JobScheduler.THREAD_PREFIX + "relay"),
                new LedgerOutboxTable(units),
                EntryPostedEvents::envelope,
                // Made when first needed, and again after a failure: an address that does not resolve yet must not
                // stop the start.
                () -> RelayProducers.create(servers, "ledger-outbox-relay"),
                new OutboxRelay.Lead(
                        () -> leadership.leads(Job.OUTBOX_RELAY),
                        () -> metrics.leaderChanged(Job.OUTBOX_RELAY),
                        leadership::giveUp),
                telemetry.getIfAvailable(GlobalOpenTelemetry::get).getMeter("dev.atlas.ledger"));
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> startRelay(OutboxRelay relay) {
        return event -> relay.start();
    }

    // Before the pools close, like the scheduled jobs.
    @Bean
    ApplicationListener<ContextClosedEvent> stopRelay(OutboxRelay relay) {
        return event -> relay.close();
    }

    private static String instance() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
