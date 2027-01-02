package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.ledger.adapter.in.grpc.LedgerGrpcService;
import dev.atlas.ledger.adapter.in.ops.OpsServer;
import dev.atlas.ledger.adapter.out.postgres.ConnectionEviction;
import dev.atlas.ledger.adapter.out.postgres.JooqPlatformUnitOfWork;
import dev.atlas.ledger.adapter.out.postgres.JooqSchemaVersion;
import dev.atlas.ledger.adapter.out.postgres.JooqTenantUnitOfWork;
import dev.atlas.ledger.adapter.out.telemetry.OpenTelemetryTraceContext;
import dev.atlas.ledger.application.GetBalance;
import dev.atlas.ledger.application.GetBalanceService;
import dev.atlas.ledger.application.GetTrialBalance;
import dev.atlas.ledger.application.ListEntries;
import dev.atlas.ledger.application.ListEntriesService;
import dev.atlas.ledger.application.OpenAccount;
import dev.atlas.ledger.application.OpenAccountService;
import dev.atlas.ledger.application.PostEntry;
import dev.atlas.ledger.application.PostEntryService;
import dev.atlas.ledger.application.Readiness;
import dev.atlas.ledger.application.TrialBalanceService;
import dev.atlas.ledger.application.UuidV7;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.SchemaVersion;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.application.port.out.TraceContext;
import java.security.SecureRandom;
import java.time.Duration;
import javax.sql.DataSource;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class LedgerConfig {

    /** The lowest schema version this build can run against. Raise it with a migration the code depends on. */
    private static final int LOWEST_SCHEMA_VERSION = 3;

    // Two pools, one for each runtime role. The service never has the migrator's credentials.
    @Bean(destroyMethod = "close")
    HikariDataSource platformDataSource(Environment environment) {
        return new HikariDataSource(pool(
                "platform",
                require(environment, "LEDGER_DB_URL"),
                require(environment, "LEDGER_DB_USER"),
                require(environment, "LEDGER_DB_PASSWORD")));
    }

    @Bean(destroyMethod = "close")
    HikariDataSource tenantDataSource(Environment environment) {
        var config = pool(
                "tenant",
                require(environment, "LEDGER_DB_URL"),
                require(environment, "LEDGER_DB_TENANT_USER"),
                require(environment, "LEDGER_DB_TENANT_PASSWORD"));
        // No connection is held while there is no tenant work.
        config.setMinimumIdle(0);
        return new HikariDataSource(config);
    }

    /** The timeouts are those of the architecture, section 7.5. */
    private static HikariConfig pool(String name, String url, String user, String password) {
        var config = new HikariConfig();
        config.setPoolName(name);
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        // The locking in a posting relies on it: a statement sees what committed before it began.
        // Run on every new connection. Hikari's own isolation setting is skipped when it matches what the first
        // connection had, so it would not hold if the database's default changed afterwards.
        config.setConnectionInitSql("SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL READ COMMITTED");
        config.setExceptionOverride(new ConnectionEviction());
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "10");
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.setConnectionTimeout(Duration.ofSeconds(2).toMillis());
        config.setValidationTimeout(Duration.ofSeconds(1).toMillis());
        config.setMaxLifetime(Duration.ofMinutes(5).toMillis());
        // Start without a database. Readiness reports it, and a database outage must not restart the service.
        config.setInitializationFailTimeout(-1);
        return config;
    }

    @Bean
    PlatformUnitOfWork platformUnitOfWork(@Qualifier("platformDataSource") DataSource dataSource) {
        return new JooqPlatformUnitOfWork(DSL.using(dataSource, SQLDialect.POSTGRES));
    }

    @Bean
    TenantUnitOfWork tenantUnitOfWork(@Qualifier("tenantDataSource") DataSource dataSource) {
        return new JooqTenantUnitOfWork(DSL.using(dataSource, SQLDialect.POSTGRES));
    }

    @Bean
    SchemaVersion schemaVersion(@Qualifier("platformDataSource") DataSource dataSource) {
        return new JooqSchemaVersion(DSL.using(dataSource, SQLDialect.POSTGRES));
    }

    @Bean
    GetBalance getBalance(PlatformUnitOfWork platform, TenantUnitOfWork tenant) {
        return new GetBalanceService(platform, tenant);
    }

    @Bean
    ListEntries listEntries(PlatformUnitOfWork platform, TenantUnitOfWork tenant) {
        return new ListEntriesService(platform, tenant);
    }

    @Bean
    GetTrialBalance getTrialBalance(PlatformUnitOfWork units) {
        return new TrialBalanceService(units);
    }

    @Bean
    UuidV7 ids() {
        return new UuidV7(new SecureRandom());
    }

    @Bean
    OpenAccount openAccount(PlatformUnitOfWork units, UuidV7 ids) {
        return new OpenAccountService(units, ids);
    }

    @Bean
    TraceContext traceContext() {
        return new OpenTelemetryTraceContext();
    }

    @Bean
    PostEntry postEntry(PlatformUnitOfWork units, UuidV7 ids, TraceContext traces) {
        return new PostEntryService(units, ids, traces);
    }

    @Bean
    LedgerGrpcService ledgerGrpcService(
            GetBalance getBalance,
            OpenAccount openAccount,
            PostEntry postEntry,
            ListEntries listEntries,
            GetTrialBalance getTrialBalance) {
        return new LedgerGrpcService(getBalance, openAccount, postEntry, listEntries, getTrialBalance);
    }

    @Bean
    Readiness readiness(SchemaVersion schemaVersion) {
        return new Readiness(schemaVersion, LOWEST_SCHEMA_VERSION);
    }

    @Bean(destroyMethod = "close")
    OpsServer opsServer(Environment environment, Readiness readiness) {
        return new OpsServer(environment.getProperty("LEDGER_OPS_PORT", Integer.class, 8081), readiness);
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
