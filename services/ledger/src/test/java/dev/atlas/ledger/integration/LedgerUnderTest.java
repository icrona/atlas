package dev.atlas.ledger.integration;

import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.ledger.adapter.in.ops.OpsServer;
import dev.atlas.ledger.config.LedgerApplication;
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
final class LedgerUnderTest {

    static final String MIGRATOR = "ledger_migrator";
    static final String MIGRATOR_PASSWORD = "dev-only-migrator";
    static final String PLATFORM = "ledger_platform";
    static final String PLATFORM_PASSWORD = "dev-only-platform";
    static final String TENANT = "ledger_tenant";
    static final String TENANT_PASSWORD = "dev-only-tenant";
    static final String CHECKER = "ledger_checker";
    static final String CHECKER_PASSWORD = "dev-only-checker";
    static final String BANK_SAFEGUARDING_ID = "00000000-0000-7000-8000-000000000001";

    private LedgerUnderTest() {}

    static PostgreSQLContainer startDatabase() {
        var image = DockerImageName.parse(System.getProperty("atlas.postgres.image"))
                .asCompatibleSubstituteFor("postgres");
        var database = new PostgreSQLContainer(image)
                .withEnv("LEDGER_DB_MIGRATOR_PASSWORD", MIGRATOR_PASSWORD)
                .withEnv("LEDGER_DB_PASSWORD", PLATFORM_PASSWORD)
                .withEnv("LEDGER_DB_TENANT_PASSWORD", TENANT_PASSWORD)
                .withEnv("LEDGER_DB_CHECKER_PASSWORD", CHECKER_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath("db/init-roles.sh", 0755),
                        "/docker-entrypoint-initdb.d/10-ledger-roles.sh");
        database.start();
        return database;
    }

    static String url(PostgreSQLContainer database) {
        return "jdbc:postgresql://" + database.getHost() + ":" + database.getMappedPort(5432) + "/ledger";
    }

    /** Runs the real migration step, as the one-shot container does. */
    static void migrate(PostgreSQLContainer database) {
        LedgerApplication.main(new String[] {
            "migrate",
            "--LEDGER_DB_URL=" + url(database),
            "--LEDGER_DB_MIGRATOR_USER=" + MIGRATOR,
            "--LEDGER_DB_MIGRATOR_PASSWORD=" + MIGRATOR_PASSWORD
        });
    }

    static Connection connect(PostgreSQLContainer database, String user, String password) throws SQLException {
        return DriverManager.getConnection(url(database), user, password);
    }

    static ConfigurableApplicationContext serve(
            PostgreSQLContainer database, ApplicationContextInitializer<?>... initializers) {
        return serve(database, List.of(), initializers);
    }

    static ConfigurableApplicationContext serve(
            PostgreSQLContainer database, List<String> settings, ApplicationContextInitializer<?>... initializers) {
        var arguments = new ArrayList<>(List.of(
                "--LEDGER_DB_URL=" + url(database),
                "--LEDGER_DB_USER=" + PLATFORM,
                "--LEDGER_DB_PASSWORD=" + PLATFORM_PASSWORD,
                "--LEDGER_DB_TENANT_USER=" + TENANT,
                "--LEDGER_DB_TENANT_PASSWORD=" + TENANT_PASSWORD,
                "--LEDGER_GRPC_PORT=0",
                "--LEDGER_OPS_PORT=0",
                // Long, so that a busy machine does not turn a call away. The shedding test sets its own.
                "--LEDGER_DB_CONNECTION_WAIT_MS=10000"));
        arguments.addAll(List.of(TestTokens.ledgerSettings()));
        for (var setting : settings) {
            // A setting of the test replaces the default of the same name.
            var name = setting.substring(0, setting.indexOf('=') + 1);
            arguments.removeIf(argument -> argument.startsWith(name));
            arguments.add(setting);
        }
        return new SpringApplicationBuilder(LedgerApplication.class)
                .initializers(initializers)
                .run(arguments.toArray(String[]::new));
    }

    static ManagedChannel channel(ConfigurableApplicationContext ledger) {
        var port = ledger.getBean(GrpcServerLifecycle.class).getPort();
        return ManagedChannelBuilder.forAddress("localhost", port)
                .usePlaintext()
                .build();
    }

    static GetBalanceRequest balanceOf(String accountId) {
        return GetBalanceRequest.newBuilder().setAccountId(accountId).build();
    }

    static int opsPort(ConfigurableApplicationContext ledger) {
        return ledger.getBean(OpsServer.class).port();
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
