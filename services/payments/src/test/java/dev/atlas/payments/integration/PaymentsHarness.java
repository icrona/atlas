package dev.atlas.payments.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.rpc.BadRequest;
import com.google.rpc.ErrorInfo;
import dev.atlas.contracts.payments.v1.FeeRule;
import dev.atlas.contracts.payments.v1.PaymentsServiceGrpc;
import dev.atlas.contracts.payments.v1.RegisterMarketplaceRequest;
import dev.atlas.contracts.payments.v1.RegisterSellerRequest;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A migrated database, a ledger that stands in, and payments served on both. */
final class PaymentsHarness implements AutoCloseable {

    final PostgreSQLContainer database;
    final FakeLedger ledger;
    final ConfigurableApplicationContext payments;
    final ManagedChannel channel;

    private PaymentsHarness(
            PostgreSQLContainer database,
            FakeLedger ledger,
            List<String> settings,
            ApplicationContextInitializer<?>... initializers) {
        this.database = database;
        this.ledger = ledger;
        this.payments = PaymentsUnderTest.serve(database, ledger, settings, initializers);
        this.channel = PaymentsUnderTest.channel(payments);
    }

    static PaymentsHarness start(List<String> settings, ApplicationContextInitializer<?>... initializers) {
        var database = PaymentsUnderTest.startDatabase();
        var ledger = new FakeLedger();
        try {
            PaymentsUnderTest.migrate(database);
            return new PaymentsHarness(database, ledger, settings, initializers);
        } catch (RuntimeException e) {
            ledger.close();
            database.close();
            throw e;
        }
    }

    static PaymentsHarness start() {
        return start(List.of());
    }

    @Override
    public void close() {
        channel.shutdownNow();
        payments.close();
        ledger.close();
        database.close();
    }

    /** A stub with no token. */
    PaymentsServiceGrpc.PaymentsServiceBlockingStub bare() {
        return PaymentsServiceGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    /** The operator's backend, as {@code edge-api} signs for it. */
    PaymentsServiceGrpc.PaymentsServiceBlockingStub asOperator() {
        return bare().withInterceptors(TestTokens.bearer(
                TestTokens.from("edge-api").claim("sub", "operator-1").sign()));
    }

    /** A marketplace's API key, as {@code edge-api} signs for it. */
    PaymentsServiceGrpc.PaymentsServiceBlockingStub asMarketplace(UUID marketplaceId) {
        return bare().withInterceptors(TestTokens.bearer(TestTokens.from("edge-api")
                .marketplace(marketplaceId)
                .claim("sub", "key-1")
                .claim("role", "marketplace_api")
                .sign()));
    }

    static RegisterMarketplaceRequest marketplace(UUID id, int rateBps, long fixedMinor) {
        return RegisterMarketplaceRequest.newBuilder()
                .setMarketplaceId(id.toString())
                .setFeeRule(FeeRule.newBuilder().setRateBps(rateBps).setFixedMinor(fixedMinor))
                .build();
    }

    static RegisterSellerRequest seller(UUID id) {
        return RegisterSellerRequest.newBuilder().setSellerId(id.toString()).build();
    }

    Connection connect(String user, String password) throws SQLException {
        return PaymentsUnderTest.connect(database, user, password);
    }

    /** The first column of the first row, read by the superuser. */
    String query(String sql) {
        try (var connection = connect(database.getUsername(), database.getPassword());
                var statement = connection.createStatement();
                var result = statement.executeQuery(sql)) {
            return result.next() ? result.getString(1) : null;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    static void assertFails(Runnable call, Status.Code code, String reason) {
        var failure = failure(call);
        assertThat(failure.getStatus().getCode()).isEqualTo(code);
        assertThat(details(failure, ErrorInfo.class).stream().map(ErrorInfo::getReason))
                .containsExactlyElementsOf(reason == null ? List.of() : List.of(reason));
    }

    /** The fields a refused request names. */
    static List<String> fields(Runnable call) {
        var failure = failure(call);
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        return details(failure, BadRequest.class).stream()
                .flatMap(bad -> bad.getFieldViolationsList().stream())
                .map(BadRequest.FieldViolation::getField)
                .toList();
    }

    private static StatusRuntimeException failure(Runnable call) {
        try {
            call.run();
        } catch (StatusRuntimeException e) {
            return e;
        }
        throw new AssertionError("The call did not fail");
    }

    private static <T extends com.google.protobuf.Message> List<T> details(
            StatusRuntimeException failure, Class<T> type) {
        var status = StatusProto.fromThrowable(failure);
        return status.getDetailsList().stream()
                .filter(detail -> detail.is(type))
                .map(detail -> {
                    try {
                        return detail.unpack(type);
                    } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                        throw new IllegalStateException(e);
                    }
                })
                .toList();
    }
}
