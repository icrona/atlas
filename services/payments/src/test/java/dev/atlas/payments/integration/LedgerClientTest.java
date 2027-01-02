package dev.atlas.payments.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import dev.atlas.libs.token.InternalTokenSigner;
import dev.atlas.libs.token.TokenKeys;
import dev.atlas.payments.adapter.out.ledger.GrpcLedger;
import dev.atlas.payments.application.LedgerException;
import dev.atlas.payments.application.LedgerException.Outcome;
import dev.atlas.payments.domain.AccountOpening;
import dev.atlas.payments.domain.AccountType;
import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.MarketplaceId;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the client of the ledger makes of each answer, and what it sends. */
class LedgerClientTest {

    private final FakeLedger fake = new FakeLedger();
    private final TestTelemetry telemetry = new TestTelemetry();
    private final GrpcLedger client = new GrpcLedger(
            fake.address(),
            new InternalTokenSigner(
                    "payments",
                    TokenKeys.privateKey("test", TestTokens.devValue("PAYMENTS_DEV_TOKEN_PRIVATE_KEY")),
                    Clock.systemUTC()),
            Duration.ofSeconds(3),
            telemetry.sdk.getMeter("test"));

    @AfterEach
    void stop() {
        client.close();
        fake.close();
    }

    @ParameterizedTest
    @CsvSource({
        "ABORTED, BUSY",
        "RESOURCE_EXHAUSTED, OVERLOADED",
        "UNAVAILABLE, UNKNOWN",
        "DEADLINE_EXCEEDED, UNKNOWN",
        "INTERNAL, UNKNOWN",
        "UNKNOWN, UNKNOWN",
        "CANCELLED, UNKNOWN",
        "ALREADY_EXISTS, KEY_USED_DIFFERENTLY",
        "INVALID_ARGUMENT, DEFECT",
        "NOT_FOUND, DEFECT",
        "FAILED_PRECONDITION, DEFECT",
        "PERMISSION_DENIED, DEFECT",
        "UNAUTHENTICATED, DEFECT",
        "UNIMPLEMENTED, DEFECT"
    })
    void slice4_eachStatusOfTheLedgerHasOneOutcomeAndIsCounted(Status.Code status, Outcome outcome) {
        fake.before = call -> {
            throw Status.fromCode(status).asRuntimeException();
        };

        var failure = failure();

        assertThat(failure.outcome()).isEqualTo(outcome);
        assertThat(failure.code()).isEmpty();
        assertThat(failure.deadlinePassed()).isEqualTo(status == Status.Code.DEADLINE_EXCEEDED);
        assertThat(telemetry.answers("atlas_ledger_answers")).isEqualTo(Map.of("OpenAccount " + status, 1L));
    }

    @Test
    void slice4_theLedgersDetailCodeIsOnTheOutcome() {
        fake.before = call -> {
            throw StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                    .setCode(Status.Code.ABORTED.value())
                    .addDetails(Any.pack(
                            ErrorInfo.newBuilder().setReason("RESOURCE_BUSY").build()))
                    .build());
        };

        assertThat(failure().code()).contains("RESOURCE_BUSY");
    }

    @Test
    void slice4_aLedgerThatCannotBeReachedLeavesTheOutcomeUnknown() {
        fake.close();

        assertThat(failure().outcome()).isEqualTo(Outcome.UNKNOWN);
    }

    @Test
    void slice4_anAnswerIsCounted() {
        client.openAccount(caller(), opening());

        assertThat(telemetry.answers("atlas_ledger_answers")).isEqualTo(Map.of("OpenAccount OK", 1L));
    }

    @Test
    void slice4_aCallInsideASpanCarriesItsTrace() {
        var trace = "4bf92f3577b34da6a3ce929d0e0e4736";
        var span = Span.wrap(
                SpanContext.create(trace, "00f067aa0ba902b7", TraceFlags.getSampled(), TraceState.getDefault()));

        try (var scope = span.makeCurrent()) {
            client.openAccount(caller(), opening());
        }

        assertThat(fake.calls.getFirst().traceparent()).isEqualTo("00-" + trace + "-00f067aa0ba902b7-01");
    }

    private LedgerException failure() {
        return catchThrowableOfType(LedgerException.class, () -> client.openAccount(caller(), opening()));
    }

    private static Caller caller() {
        return new Caller("edge-api", "operator-1", "ops_admin", Optional.empty());
    }

    private static AccountOpening opening() {
        return AccountOpening.ofMarketplace(new MarketplaceId(UUID.randomUUID()), AccountType.MARKETPLACE_FEES);
    }
}
