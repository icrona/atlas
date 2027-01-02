package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.ledger.adapter.in.grpc.LedgerGrpcService;
import dev.atlas.ledger.adapter.in.ops.OpsServer;
import dev.atlas.ledger.adapter.out.postgres.JooqAccountRepository;
import dev.atlas.ledger.adapter.out.postgres.JooqSchemaVersion;
import dev.atlas.ledger.application.GetBalance;
import dev.atlas.ledger.application.GetBalanceService;
import dev.atlas.ledger.application.Readiness;
import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.application.port.out.SchemaVersion;
import java.time.Duration;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
class LedgerConfig {

    /** The lowest schema version this build can run against. Raise it with a migration the code depends on. */
    private static final int LOWEST_SCHEMA_VERSION = 1;

    /** The runtime role only. The timeouts are those of the architecture, section 7.5. */
    @Bean(destroyMethod = "close")
    HikariDataSource dataSource(Environment environment) {
        var config = new HikariConfig();
        config.setJdbcUrl(require(environment, "LEDGER_DB_URL"));
        config.setUsername(require(environment, "LEDGER_DB_USER"));
        config.setPassword(require(environment, "LEDGER_DB_PASSWORD"));
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "10");
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.setConnectionTimeout(Duration.ofSeconds(2).toMillis());
        config.setValidationTimeout(Duration.ofSeconds(1).toMillis());
        config.setMaxLifetime(Duration.ofMinutes(5).toMillis());
        // Start without a database. Readiness reports it, and a database outage must not restart the service.
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    @Bean
    DSLContext dslContext(DataSource dataSource) {
        return DSL.using(dataSource, SQLDialect.POSTGRES);
    }

    @Bean
    AccountRepository accountRepository(DSLContext sql) {
        return new JooqAccountRepository(sql);
    }

    @Bean
    SchemaVersion schemaVersion(DSLContext sql) {
        return new JooqSchemaVersion(sql);
    }

    @Bean
    GetBalance getBalance(AccountRepository accounts) {
        return new GetBalanceService(accounts);
    }

    @Bean
    LedgerGrpcService ledgerGrpcService(GetBalance getBalance) {
        return new LedgerGrpcService(getBalance);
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
