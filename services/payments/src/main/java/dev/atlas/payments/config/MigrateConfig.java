package dev.atlas.payments.config;

import static dev.atlas.payments.config.RequiredSettings.require;

import dev.atlas.payments.adapter.out.postgres.SchemaMigrator;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

// No @Configuration on purpose: the component scan of the serving application must not find this class.
class MigrateConfig {

    @Bean
    ApplicationRunner migrate(Environment environment) {
        return args -> SchemaMigrator.migrate(
                require(environment, "PAYMENTS_DB_URL"),
                require(environment, "PAYMENTS_DB_MIGRATOR_USER"),
                require(environment, "PAYMENTS_DB_MIGRATOR_PASSWORD"));
    }
}
