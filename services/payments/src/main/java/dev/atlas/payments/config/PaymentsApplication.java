package dev.atlas.payments.config;

import java.security.Security;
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
public class PaymentsApplication {

    /** How long a resolved name may be kept, so that a new address is found soon (brief M3a-1, "Limits and calls"). */
    static final String NAME_CACHE_SECONDS = "2";

    public static void main(String[] args) {
        // First, so that the check starts nothing else.
        if (args.length > 0 && args[0].equals("healthcheck")) {
            System.exit(HealthCheck.run(System.getenv("PAYMENTS_OPS_PORT")));
        }
        keepNamesBriefly();
        // jOOQ's start-up banner is not JSON.
        System.setProperty("org.jooq.no-logo", "true");
        System.setProperty("org.jooq.no-tips", "true");
        if (args.length > 0 && args[0].equals("migrate")) {
            new SpringApplicationBuilder(MigrateConfig.class)
                    .web(WebApplicationType.NONE)
                    .run(args)
                    .close();
        } else {
            SpringApplication.run(PaymentsApplication.class, args);
        }
    }

    // The JVM reads the security property. gRPC's resolver reads the system property of the same name.
    static void keepNamesBriefly() {
        Security.setProperty("networkaddress.cache.ttl", NAME_CACHE_SECONDS);
        Security.setProperty("networkaddress.cache.negative.ttl", NAME_CACHE_SECONDS);
        System.setProperty("networkaddress.cache.ttl", NAME_CACHE_SECONDS);
    }
}
