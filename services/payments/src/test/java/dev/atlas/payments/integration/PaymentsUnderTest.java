package dev.atlas.payments.integration;

import dev.atlas.payments.adapter.in.ops.OpsServer;
import dev.atlas.payments.config.PaymentsApplication;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/** A PostgreSQL set up as in the real environments, and the service started on it. Passwords are test values. */
final class PaymentsUnderTest {

    static final String MIGRATOR = "payments_migrator";
    static final String MIGRATOR_PASSWORD = "dev-only-migrator";
    static final String PLATFORM = "payments_platform";
    static final String PLATFORM_PASSWORD = "dev-only-platform";
    static final String TENANT = "payments_tenant";
    static final String TENANT_PASSWORD = "dev-only-tenant";
    static final String CHECKER = "payments_checker";
    static final String CHECKER_PASSWORD = "dev-only-checker";

    private PaymentsUnderTest() {}

    static PostgreSQLContainer startDatabase() {
        var image = DockerImageName.parse(System.getProperty("atlas.postgres.image"))
                .asCompatibleSubstituteFor("postgres");
        var database = new PostgreSQLContainer(image)
                .withEnv("PAYMENTS_DB_MIGRATOR_PASSWORD", MIGRATOR_PASSWORD)
                .withEnv("PAYMENTS_DB_PASSWORD", PLATFORM_PASSWORD)
                .withEnv("PAYMENTS_DB_TENANT_PASSWORD", TENANT_PASSWORD)
                .withEnv("PAYMENTS_DB_CHECKER_PASSWORD", CHECKER_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath("db/init-roles.sh", 0755),
                        "/docker-entrypoint-initdb.d/10-payments-roles.sh");
        database.start();
        return database;
    }

    static String url(PostgreSQLContainer database) {
        return "jdbc:postgresql://" + database.getHost() + ":" + database.getMappedPort(5432) + "/payments";
    }

    /** Runs the real migration step, as the one-shot container does. */
    static void migrate(PostgreSQLContainer database) {
        PaymentsApplication.main(new String[] {
            "migrate",
            "--PAYMENTS_DB_URL=" + url(database),
            "--PAYMENTS_DB_MIGRATOR_USER=" + MIGRATOR,
            "--PAYMENTS_DB_MIGRATOR_PASSWORD=" + MIGRATOR_PASSWORD
        });
    }

    static Connection connect(PostgreSQLContainer database, String user, String password) throws SQLException {
        return DriverManager.getConnection(url(database), user, password);
    }

    static ConfigurableApplicationContext serve(
            PostgreSQLContainer database,
            FakeLedger ledger,
            List<String> settings,
            ApplicationContextInitializer<?>... initializers) {
        var arguments = new ArrayList<>(List.of(
                "--PAYMENTS_DB_URL=" + url(database),
                "--PAYMENTS_DB_USER=" + PLATFORM,
                "--PAYMENTS_DB_PASSWORD=" + PLATFORM_PASSWORD,
                "--PAYMENTS_DB_TENANT_USER=" + TENANT,
                "--PAYMENTS_DB_TENANT_PASSWORD=" + TENANT_PASSWORD,
                "--PAYMENTS_GRPC_PORT=0",
                "--PAYMENTS_OPS_PORT=0",
                // Long, so that a busy machine does not turn a call away.
                "--PAYMENTS_DB_CONNECTION_WAIT_MS=10000",
                "--PAYMENTS_LEDGER_ADDR=" + ledger.address(),
                "--ATLAS_PROFILE=ci",
                "--PAYMENTS_EDGE_API_PUBLIC_KEY=" + TestTokens.devValue("LEDGER_EDGE_API_PUBLIC_KEY"),
                "--PAYMENTS_TOKEN_PRIVATE_KEY=" + TestTokens.devValue("PAYMENTS_DEV_TOKEN_PRIVATE_KEY")));
        for (var setting : settings) {
            // A setting of the test replaces the default of the same name.
            var name = setting.substring(0, setting.indexOf('=') + 1);
            arguments.removeIf(argument -> argument.startsWith(name));
            arguments.add(setting);
        }
        return new SpringApplicationBuilder(PaymentsApplication.class)
                .initializers(initializers)
                .run(arguments.toArray(String[]::new));
    }

    static ManagedChannel channel(ConfigurableApplicationContext payments) {
        var port = payments.getBean(GrpcServerLifecycle.class).getPort();
        return ManagedChannelBuilder.forAddress("localhost", port)
                .usePlaintext()
                .build();
    }

    static int opsPort(ConfigurableApplicationContext payments) {
        return payments.getBean(OpsServer.class).port();
    }

    static int get(int port, String path) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }
}
