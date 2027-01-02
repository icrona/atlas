package dev.atlas.libs.leader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class AdvisoryLocksTest {

    @Test
    void oneSessionHoldsALockUntilItEndsAndNamesItself() throws SQLException, InterruptedException {
        try (var database = postgres()) {
            database.start();
            try (var first = locks(database, "first");
                    var second = locks(database, "second")) {
                assertThat(first.tryHold(3)).isTrue();
                assertThat(first.tryHold(3)).isTrue();
                assertThat(second.tryHold(3)).isFalse();
                assertThat(second.tryHold(4)).isTrue();

                try (var connection = DriverManager.getConnection(
                                database.getJdbcUrl(), database.getUsername(), database.getPassword());
                        var statement = connection.createStatement()) {
                    try (var result = statement.executeQuery("SELECT pg_terminate_backend(pid, 5000)::text || ' ' ||"
                            + " application_name FROM pg_stat_activity WHERE application_name = 'first'")) {
                        assertThat(result.next())
                                .as("the session is found by its name")
                                .isTrue();
                        assertThat(result.getString(1)).isEqualTo("true first");
                    }
                }

                // The session is gone, and with it the lock: asking says so, and the other takes it.
                assertThat(second.tryHold(3)).isTrue();
                assertThatThrownBy(() -> first.tryHold(3))
                        .isInstanceOf(SQLException.class)
                        .hasMessage("The session of the leader locks is gone");
                assertThat(first.tryHold(3)).isFalse();
                second.releaseAll();
                // The server ends the session a moment after the client has closed it.
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!first.tryHold(3)) {
                    assertThat(System.nanoTime())
                            .as("the released lock was free")
                            .isLessThan(deadline);
                    Thread.sleep(20);
                }
            }
        }
    }

    @Test
    void aServerThatIsSilentIsNotReportedAsAnEndedSession() throws SQLException {
        try (var database = postgres()) {
            database.start();
            try (var locks = locks(database, "silent")) {
                assertThat(locks.tryHold(3)).isTrue();
                var docker = database.getDockerClient();
                docker.pauseContainerCmd(database.getContainerId()).exec();
                try {
                    assertThatThrownBy(() -> locks.tryHold(3))
                            .isInstanceOf(SQLException.class)
                            .hasMessage("The session of the leader locks did not answer in 2 s");
                } finally {
                    docker.unpauseContainerCmd(database.getContainerId()).exec();
                }
            }
        }
    }

    private static PostgreSQLContainer postgres() {
        var image = DockerImageName.parse(System.getProperty("atlas.postgres.image"))
                .asCompatibleSubstituteFor("postgres");
        return new PostgreSQLContainer(image);
    }

    private static AdvisoryLocks locks(PostgreSQLContainer database, String name) {
        return new AdvisoryLocks(database.getJdbcUrl(), database.getUsername(), database.getPassword(), name);
    }
}
