package dev.atlas.payments.integration;

import static dev.atlas.payments.integration.PaymentsHarness.assertFails;

import dev.atlas.contracts.payments.v1.PaymentsServiceGrpc;
import io.grpc.CallOptions;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.stub.ClientCalls;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Acceptance test 27, for payments: the token check and every row of the allow-list. */
class TokenAcceptanceTest {

    private record Rule(boolean marketplace, Set<String> roles) {}

    private static final Set<String> READERS = Set.of("marketplace_api", "marketplace_viewer", "marketplace_admin");

    // The contract, written out again: a change to the allow-list has to be made twice.
    private static final Map<String, Rule> ALLOWED = Map.of(
            "RegisterMarketplace", new Rule(false, Set.of("ops_admin", "service")),
            "RegisterSeller", new Rule(true, Set.of("marketplace_api")),
            "CreatePayment", new Rule(true, Set.of("marketplace_api")),
            "ReleasePayment", new Rule(true, Set.of("marketplace_api")),
            "GetPayment", new Rule(true, READERS),
            "ListPayments", new Rule(true, READERS),
            "IngestBankCredit", new Rule(false, Set.of("service")),
            "AssignBankCredit", new Rule(false, Set.of("ops_agent")));

    private static final List<String> ROLES = List.of(
            "ops_viewer",
            "ops_agent",
            "ops_admin",
            "marketplace_viewer",
            "marketplace_admin",
            "marketplace_api",
            "service",
            "root");

    private static PaymentsHarness harness;

    @BeforeAll
    static void start() {
        harness = PaymentsHarness.start();
    }

    @AfterAll
    static void stop() {
        harness.close();
    }

    @Test
    void acceptance27_slice4_aTokenThatIsMissingExpiredBadlySignedOrForAnotherServiceIsRefused() {
        var now = Instant.now();
        PrivateKey stranger = TestTokens.newKeyPair().getPrivate();
        List<Supplier<String>> refused = List.of(
                () -> TestTokens.from("edge-api")
                        .times(now.minusSeconds(120), now.minusSeconds(60))
                        .sign(),
                () -> TestTokens.from("edge-api").signedWith(stranger).sign(),
                () -> TestTokens.from("edge-api").claim("aud", "ledger").sign(),
                () -> TestTokens.from("edge-api").unsigned(),
                // Signed rightly, by a service that may not call.
                () -> TestTokens.from("payments").sign(),
                () -> TestTokens.from("edge-api")
                        .claim("iss", "recon")
                        .signedWith(stranger)
                        .sign(),
                () -> TestTokens.from("edge-api").without("sub").sign(),
                () -> "not a token");
        var request = PaymentsHarness.marketplace(UUID.randomUUID(), 1, 1);

        assertFails(() -> harness.bare().registerMarketplace(request), Status.Code.UNAUTHENTICATED, "INVALID_TOKEN");
        for (var token : refused) {
            assertFails(
                    () -> harness.bare()
                            .withInterceptors(TestTokens.bearer(token.get()))
                            .registerMarketplace(request),
                    Status.Code.UNAUTHENTICATED,
                    "INVALID_TOKEN");
        }
        org.assertj.core.api.Assertions.assertThat(harness.ledger.calls).isEmpty();
    }

    // Empty requests: what is let in fails on its fields or is not built yet, and what is not let in never gets there.
    @Test
    void acceptance27_slice4_everyMethodTakesOnlyItsOwnRolesAndScope() {
        var methods = PaymentsServiceGrpc.getServiceDescriptor().getMethods();
        org.assertj.core.api.Assertions.assertThat(methods)
                .extracting(MethodDescriptor::getBareMethodName)
                .containsExactlyInAnyOrderElementsOf(ALLOWED.keySet());

        var softly = new SoftAssertions();
        for (var method : methods) {
            var rule = ALLOWED.get(method.getBareMethodName());
            var wrong = new ArrayList<String>();
            for (var marketplace : List.of(true, false)) {
                for (var role : ROLES) {
                    var token = TestTokens.from("edge-api").claim("role", role);
                    if (marketplace) {
                        token.marketplace(UUID.randomUUID());
                    }
                    var expected =
                            marketplace == rule.marketplace() && rule.roles().contains(role);
                    var status = call(method, token.sign());
                    if (expected == (status == Status.Code.PERMISSION_DENIED)) {
                        wrong.add(role + (marketplace ? " of a marketplace" : " of the platform") + ": " + status);
                    }
                }
            }
            softly.assertThat(wrong).as(method.getBareMethodName()).isEmpty();
        }
        softly.assertAll();
    }

    private static <Q, R> Status.Code call(MethodDescriptor<Q, R> method, String token) {
        var channel = io.grpc.ClientInterceptors.intercept(harness.channel, TestTokens.bearer(token));
        try {
            Q empty = method.parseRequest(new java.io.ByteArrayInputStream(new byte[0]));
            ClientCalls.blockingUnaryCall(
                    channel, method, CallOptions.DEFAULT.withDeadlineAfter(30, TimeUnit.SECONDS), empty);
            return Status.Code.OK;
        } catch (io.grpc.StatusRuntimeException e) {
            return e.getStatus().getCode();
        }
    }
}
