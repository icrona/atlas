package dev.atlas.payments.config;

import static dev.atlas.payments.config.RequiredSettings.require;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.libs.token.InternalTokenSigner;
import dev.atlas.payments.adapter.in.grpc.CallsInFlightCap;
import dev.atlas.payments.adapter.in.grpc.PaymentsGrpcService;
import dev.atlas.payments.adapter.in.grpc.TokenInterceptor;
import dev.atlas.payments.adapter.in.grpc.TokenVerifier;
import dev.atlas.payments.adapter.in.ops.OpsServer;
import dev.atlas.payments.adapter.out.ledger.GrpcLedger;
import dev.atlas.payments.adapter.out.postgres.ConnectionEviction;
import dev.atlas.payments.adapter.out.postgres.JooqPlatformUnitOfWork;
import dev.atlas.payments.adapter.out.postgres.JooqSchemaVersion;
import dev.atlas.payments.adapter.out.postgres.JooqTenantUnitOfWork;
import dev.atlas.payments.application.Readiness;
import dev.atlas.payments.application.RegisterMarketplace;
import dev.atlas.payments.application.RegisterMarketplaceService;
import dev.atlas.payments.application.RegisterSeller;
import dev.atlas.payments.application.RegisterSellerService;
import dev.atlas.payments.application.port.out.Ledger;
import dev.atlas.payments.application.port.out.PlatformUnitOfWork;
import dev.atlas.payments.application.port.out.SchemaVersion;
import dev.atlas.payments.application.port.out.TenantUnitOfWork;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.grpc.server.GlobalServerInterceptor;

@Configuration(proxyBeanMethods = false)
class PaymentsConfig {

    /** The lowest schema version this build can run against. Raise it with a migration the code depends on. */
    private static final int LOWEST_SCHEMA_VERSION = 2;

    /** The longest a call to the ledger may take: the deadline of a whole request (architecture, section 7.3). */
    private static final Duration LEDGER_DEADLINE = Duration.ofSeconds(3);

    /** How long a call waits for a connection before it is turned away (architecture, section 7.3). */
    private static final int DEFAULT_CONNECTION_WAIT_MS = 250;

    // Far above what the connections can serve at once, so that it only bounds what can pile up.
    private static final int DEFAULT_MAX_CALLS_IN_FLIGHT = 100;

    // With the readiness connection and the relay's leader session, eleven for one instance.
    private static final int DEFAULT_PLATFORM_CONNECTIONS = 6;
    private static final int DEFAULT_TENANT_CONNECTIONS = 3;

    // A pool for each runtime role. The service never has the migrator's credentials.
    @Bean(destroyMethod = "close")
    HikariDataSource platformDataSource(Environment environment) {
        return new HikariDataSource(pool(
                "platform",
                require(environment, "PAYMENTS_DB_URL"),
                require(environment, "PAYMENTS_DB_USER"),
                require(environment, "PAYMENTS_DB_PASSWORD"),
                platformConnections(environment),
                connectionWait(environment)));
    }

    @Bean(destroyMethod = "close")
    HikariDataSource tenantDataSource(Environment environment) {
        return new HikariDataSource(pool(
                "tenant",
                require(environment, "PAYMENTS_DB_URL"),
                require(environment, "PAYMENTS_DB_TENANT_USER"),
                require(environment, "PAYMENTS_DB_TENANT_PASSWORD"),
                tenantConnections(environment),
                connectionWait(environment)));
    }

    // Readiness has a connection of its own, so that it does not queue behind requests and take a busy instance out
    // of service.
    @Bean(destroyMethod = "close")
    HikariDataSource readinessDataSource(Environment environment) {
        return new HikariDataSource(pool(
                "readiness",
                require(environment, "PAYMENTS_DB_URL"),
                require(environment, "PAYMENTS_DB_USER"),
                require(environment, "PAYMENTS_DB_PASSWORD"),
                1,
                Duration.ofSeconds(2)));
    }

    // Settable, so that a test that is not about shedding does not depend on how busy its machine is.
    static Duration connectionWait(Environment environment) {
        return Duration.ofMillis(
                environment.getProperty("PAYMENTS_DB_CONNECTION_WAIT_MS", Integer.class, DEFAULT_CONNECTION_WAIT_MS));
    }

    private static int platformConnections(Environment environment) {
        return environment.getProperty("PAYMENTS_DB_POOL_SIZE", Integer.class, DEFAULT_PLATFORM_CONNECTIONS);
    }

    private static int tenantConnections(Environment environment) {
        return environment.getProperty("PAYMENTS_DB_TENANT_POOL_SIZE", Integer.class, DEFAULT_TENANT_CONNECTIONS);
    }

    /** The timeouts are those of the architecture, section 7.5. */
    private static HikariConfig pool(
            String name, String url, String user, String password, int size, Duration connectionWait) {
        var config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(size);
        // The claims of a saga step rely on it: a statement sees what committed before it began.
        // Run on every new connection. Hikari's own isolation setting is skipped when it matches what the first
        // connection had, so it would not hold if the database's default changed afterwards.
        config.setConnectionInitSql("SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED");
        config.setExceptionOverride(new ConnectionEviction());
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "10");
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.setConnectionTimeout(connectionWait.toMillis());
        // Not longer than the wait for a connection, which it is part of.
        config.setValidationTimeout(Math.min(connectionWait.toMillis(), 1_000));
        config.setMaxLifetime(Duration.ofMinutes(5).toMillis());
        // Start without a database. Readiness reports it, and a database outage must not restart the service.
        config.setInitializationFailTimeout(-1);
        return config;
    }

    @Bean
    PlatformUnitOfWork platformUnitOfWork(
            @Qualifier("platformDataSource") DataSource dataSource, Environment environment) {
        return new JooqPlatformUnitOfWork(
                DSL.using(dataSource, SQLDialect.POSTGRES),
                platformConnections(environment),
                connectionWait(environment));
    }

    @Bean
    TenantUnitOfWork tenantUnitOfWork(@Qualifier("tenantDataSource") DataSource dataSource, Environment environment) {
        return new JooqTenantUnitOfWork(
                DSL.using(dataSource, SQLDialect.POSTGRES),
                tenantConnections(environment),
                connectionWait(environment));
    }

    @Bean
    SchemaVersion schemaVersion(@Qualifier("readinessDataSource") DataSource dataSource) {
        return new JooqSchemaVersion(DSL.using(dataSource, SQLDialect.POSTGRES));
    }

    @Bean(destroyMethod = "close")
    GrpcLedger ledger(Environment environment, ObjectProvider<OpenTelemetry> telemetry) {
        var signer = new InternalTokenSigner("payments", CallerKeys.signingKey(environment), Clock.systemUTC());
        // The Java agent, when it is attached, answers for the global instance.
        var meter = telemetry.getIfAvailable(GlobalOpenTelemetry::get).getMeter("dev.atlas.payments");
        return new GrpcLedger(require(environment, "PAYMENTS_LEDGER_ADDR"), signer, LEDGER_DEADLINE, meter);
    }

    @Bean
    RegisterMarketplace registerMarketplace(PlatformUnitOfWork units, Ledger ledger) {
        return new RegisterMarketplaceService(units, ledger);
    }

    @Bean
    RegisterSeller registerSeller(TenantUnitOfWork units, Ledger ledger) {
        return new RegisterSellerService(units, ledger);
    }

    @Bean
    PaymentsGrpcService paymentsGrpcService(RegisterMarketplace marketplaces, RegisterSeller sellers) {
        return new PaymentsGrpcService(marketplaces, sellers);
    }

    // First of the interceptors: a call above the cap costs nothing, not even the check of its token.
    @Bean
    @GlobalServerInterceptor
    @Order(Ordered.HIGHEST_PRECEDENCE)
    CallsInFlightCap callsInFlightCap(Environment environment) {
        return new CallsInFlightCap(maxCallsInFlight(environment));
    }

    static int maxCallsInFlight(Environment environment) {
        return environment.getProperty("PAYMENTS_GRPC_MAX_CALLS_IN_FLIGHT", Integer.class, DEFAULT_MAX_CALLS_IN_FLIGHT);
    }

    // Global: it stands in front of every gRPC method this process serves.
    @Bean
    @GlobalServerInterceptor
    TokenInterceptor tokenInterceptor(Environment environment) {
        return new TokenInterceptor(new TokenVerifier(CallerKeys.from(environment), Clock.systemUTC()));
    }

    @Bean
    Readiness readiness(SchemaVersion schemaVersion) {
        return new Readiness(schemaVersion, LOWEST_SCHEMA_VERSION);
    }

    @Bean(destroyMethod = "close")
    OpsServer opsServer(Environment environment, Readiness readiness) {
        return new OpsServer(environment.getProperty("PAYMENTS_OPS_PORT", Integer.class, 8081), readiness);
    }

    @Bean
    ApplicationListener<ApplicationReadyEvent> readyOnStart(Readiness readiness) {
        return event -> readiness.started();
    }

    // Spring publishes this before it stops the gRPC server, so /readyz fails first and calls in flight then finish.
    @Bean
    ApplicationListener<ContextClosedEvent> notReadyOnStop(Readiness readiness) {
        return event -> readiness.stopping();
    }
}
