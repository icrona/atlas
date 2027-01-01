package dev.atlas.ledger.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * One program, three uses. With no argument it serves. With {@code migrate} it applies the migrations and exits, so the
 * serving process never needs the migrator's credentials. With {@code healthcheck} it asks a running instance whether
 * it is ready.
 */
@SpringBootApplication
public class LedgerApplication {

    public static void main(String[] args) {
        // First, so that the check starts nothing else.
        if (args.length > 0 && args[0].equals("healthcheck")) {
            System.exit(HealthCheck.run(System.getenv("LEDGER_OPS_PORT")));
        }
        // jOOQ's start-up banner is not JSON.
        System.setProperty("org.jooq.no-logo", "true");
        System.setProperty("org.jooq.no-tips", "true");
        if (args.length > 0 && args[0].equals("migrate")) {
            new SpringApplicationBuilder(MigrateConfig.class)
                    .web(WebApplicationType.NONE)
                    .run(args)
                    .close();
        } else {
            SpringApplication.run(LedgerApplication.class, args);
        }
    }
}
