package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.adapter.out.persistence.SchemaMigrator;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

// No @Configuration on purpose: the component scan of the serving application must not find this class.
class MigrateConfig {

    @Bean
    ApplicationRunner migrate(Environment environment) {
        return args -> SchemaMigrator.migrate(
                require(environment, "LEDGER_DB_URL"),
                require(environment, "LEDGER_DB_MIGRATOR_USER"),
                require(environment, "LEDGER_DB_MIGRATOR_PASSWORD"));
    }
}
