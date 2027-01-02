package dev.atlas.payments.config;

import static dev.atlas.payments.config.RequiredSettings.require;

import dev.atlas.libs.outbox.OutboxRelay;
import dev.atlas.libs.outbox.RelayProducers;
import dev.atlas.payments.adapter.in.scheduler.JobMetrics;
import dev.atlas.payments.adapter.out.postgres.PaymentsOutboxTable;
import dev.atlas.payments.adapter.out.postgres.PostgresLeaderLocks;
import dev.atlas.payments.application.Job;
import dev.atlas.payments.application.Leadership;
import dev.atlas.payments.application.port.out.PlatformUnitOfWork;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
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

    private static final String TOPIC = "payments.events.v1";

    private static final String KAFKA = "PAYMENTS_KAFKA_BOOTSTRAP_SERVERS";

    static final class KafkaConfigured implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var address = context.getEnvironment().getProperty(KAFKA);
            return address != null && !address.isBlank();
        }
    }

    @Bean
    JobMetrics jobMetrics(ObjectProvider<OpenTelemetry> telemetry) {
        // The Java agent, when it is attached, answers for the global instance.
        return new JobMetrics(telemetry.getIfAvailable(GlobalOpenTelemetry::get).getMeter("dev.atlas.payments"));
    }

    @Bean(destroyMethod = "close")
    OutboxRelay outboxRelay(
            Environment environment,
            PlatformUnitOfWork units,
            JobMetrics metrics,
            ObjectProvider<OpenTelemetry> telemetry) {
        var servers = require(environment, "PAYMENTS_KAFKA_BOOTSTRAP_SERVERS");
        // A session of its own, named after the job and the instance, so that the relay's leader can be found. It is
        // not a bean: the scheduled jobs have theirs.
        var locks = new PostgresLeaderLocks(
                require(environment, "PAYMENTS_DB_URL"),
                require(environment, "PAYMENTS_DB_USER"),
                require(environment, "PAYMENTS_DB_PASSWORD"),
                "payments:" + Job.OUTBOX_RELAY.label() + ":" + InstanceName.get());
        var leadership = new Leadership(locks);
        var retry = environment.getProperty("PAYMENTS_LEADER_RETRY_INTERVAL", Duration.class, Duration.ofSeconds(5));
        var table = new PaymentsOutboxTable(units);
        return new OutboxRelay(
                new OutboxRelay.Settings(TOPIC, retry, "job-relay"),
                table,
                table::envelope,
                // Made when first needed, and again after a failure: an address that does not resolve yet must not
                // stop the start.
                () -> RelayProducers.create(servers, "payments-outbox-relay"),
                new OutboxRelay.Lead(
                        () -> leadership.leads(Job.OUTBOX_RELAY),
                        () -> metrics.leaderChanged(Job.OUTBOX_RELAY),
                        leadership::giveUp),
                telemetry.getIfAvailable(GlobalOpenTelemetry::get).getMeter("dev.atlas.payments"));
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> startRelay(OutboxRelay relay) {
        return event -> relay.start();
    }

    // Before the pools close: a stopping instance takes no new work and gives up its lock.
    @Bean
    ApplicationListener<ContextClosedEvent> stopRelay(OutboxRelay relay) {
        return event -> relay.close();
    }
}
