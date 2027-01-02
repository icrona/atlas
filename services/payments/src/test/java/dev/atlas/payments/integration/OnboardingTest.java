package dev.atlas.payments.integration;

import static dev.atlas.payments.integration.PaymentsHarness.assertFails;
import static dev.atlas.payments.integration.PaymentsHarness.fields;
import static dev.atlas.payments.integration.PaymentsHarness.marketplace;
import static dev.atlas.payments.integration.PaymentsHarness.seller;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.payments.v1.RegisterMarketplaceRequest;
import io.grpc.Status;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** {@code RegisterMarketplace} and {@code RegisterSeller}, with a ledger that stands in. */
class OnboardingTest {

    private static PaymentsHarness harness;

    @BeforeAll
    static void start() {
        harness = PaymentsHarness.start();
    }

    @AfterAll
    static void stop() {
        harness.close();
    }

    @BeforeEach
    void ledgerAnswers() {
        harness.ledger.before = call -> {};
        harness.ledger.calls.clear();
    }

    @Test
    void slice4_registrationOpensThreeAccountsAndStoresThemWithTheFeeRule() {
        var shop = UUID.randomUUID();

        harness.asOperator().registerMarketplace(marketplace(shop, 250, 30));

        assertThat(harness.ledger.calls)
                .extracting(call -> call.request().getIdempotencyKey())
                .containsExactly(
                        "marketplace:" + shop + ":MARKETPLACE_FEES",
                        "marketplace:" + shop + ":PAYOUTS_IN_TRANSIT",
                        "marketplace:" + shop + ":REFUNDS_IN_TRANSIT");
        assertThat(harness.ledger.calls).allSatisfy(call -> {
            assertThat(call.request().getMarketplaceId()).isEqualTo(shop.toString());
            assertThat(call.request().getCurrency()).isEqualTo("SGD");
            // The caller's actor, role and scope, passed on under the signature of payments.
            assertThat(call.claims().issuer()).isEqualTo("payments");
            assertThat(call.claims().subject()).isEqualTo("operator-1");
            assertThat(call.claims().role()).isEqualTo("ops_admin");
            assertThat(call.claims().marketplaceId()).isEmpty();
            assertThat(call.deadline()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(3));
        });
        var opened = harness.ledger.accounts();
        assertThat(harness.query("SELECT concat_ws(' ', fees_account_id, payouts_in_transit_account_id,"
                        + " refunds_in_transit_account_id) FROM payments.marketplace_accounts WHERE marketplace_id = '"
                        + shop + "'"))
                .isEqualTo(String.join(
                        " ",
                        opened.get("marketplace:" + shop + ":MARKETPLACE_FEES"),
                        opened.get("marketplace:" + shop + ":PAYOUTS_IN_TRANSIT"),
                        opened.get("marketplace:" + shop + ":REFUNDS_IN_TRANSIT")));
        assertThat(feeRule(shop)).isEqualTo("250 30");
    }

    @Test
    void slice4_aRepeatIsConfirmedWithoutTheLedgerAndNeverOverwritesTheFeeRule() {
        var shop = UUID.randomUUID();
        harness.asOperator().registerMarketplace(marketplace(shop, 250, 30));
        var confirmed = confirmedAt("marketplace_accounts", "marketplace_id", shop);
        harness.ledger.calls.clear();

        harness.asOperator().registerMarketplace(marketplace(shop, 900, 0));

        assertThat(harness.ledger.calls).isEmpty();
        assertThat(feeRule(shop)).isEqualTo("250 30");
        assertThat(confirmedAt("marketplace_accounts", "marketplace_id", shop)).isGreaterThan(confirmed);
    }

    @Test
    void slice4_twoRegistrationsAtOnceKeepOneFeeRuleAndOneSetOfAccounts() throws Exception {
        var shop = UUID.randomUUID();
        var both = new java.util.concurrent.CyclicBarrier(2);
        harness.ledger.before = call -> {
            if (call.request().getType().equals("MARKETPLACE_FEES")) {
                try {
                    both.await(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };

        var first = CompletableFuture.runAsync(() -> harness.asOperator().registerMarketplace(marketplace(shop, 1, 1)));
        var second =
                CompletableFuture.runAsync(() -> harness.asOperator().registerMarketplace(marketplace(shop, 2, 2)));
        CompletableFuture.allOf(first, second).get(60, TimeUnit.SECONDS);

        assertThat(feeRule(shop)).isIn("1 1", "2 2");
        assertThat(harness.query(
                        "SELECT count(*) FROM payments.marketplace_accounts WHERE marketplace_id = '" + shop + "'"))
                .isEqualTo("1");
    }

    // One attempt: only edge-api retries (ADR-0021).
    @ParameterizedTest
    @CsvSource({
        "UNAVAILABLE, UNAVAILABLE,",
        "ABORTED, UNAVAILABLE,",
        "DEADLINE_EXCEEDED, DEADLINE_EXCEEDED,",
        "RESOURCE_EXHAUSTED, RESOURCE_EXHAUSTED, OVERLOADED",
        "PERMISSION_DENIED, INTERNAL,",
        "ALREADY_EXISTS, INTERNAL,",
        "INTERNAL, UNAVAILABLE,"
    })
    void slice4_aFailureOfTheLedgerIsTriedOnceAndStoresNothing(
            Status.Code fromLedger, Status.Code toCaller, String reason) {
        var shop = UUID.randomUUID();
        harness.ledger.before = call -> {
            throw Status.fromCode(fromLedger).asRuntimeException();
        };

        assertFails(() -> harness.asOperator().registerMarketplace(marketplace(shop, 1, 1)), toCaller, reason);

        assertThat(harness.ledger.calls).hasSize(1);
        assertThat(feeRule(shop)).isNull();
    }

    @Test
    void slice4_aRegistrationThatStoppedHalfWayIsFinishedByARepeat() {
        var shop = UUID.randomUUID();
        harness.ledger.before = call -> {
            if (call.request().getType().equals("REFUNDS_IN_TRANSIT")) {
                throw Status.UNAVAILABLE.asRuntimeException();
            }
        };
        assertFails(
                () -> harness.asOperator().registerMarketplace(marketplace(shop, 1, 1)), Status.Code.UNAVAILABLE, null);
        var half = harness.ledger.accounts();
        harness.ledger.before = call -> {};

        harness.asOperator().registerMarketplace(marketplace(shop, 1, 1));

        // No account was opened twice.
        assertThat(harness.ledger.accounts()).containsAllEntriesOf(half);
        assertThat(feeRule(shop)).isEqualTo("1 1");
    }

    @Test
    void slice4_theCallersDeadlineReachesTheLedger() {
        var shop = UUID.randomUUID();

        harness.asOperator().withDeadlineAfter(2, TimeUnit.SECONDS).registerMarketplace(marketplace(shop, 1, 1));

        assertThat(harness.ledger.calls)
                .allSatisfy(call -> assertThat(call.deadline()).isLessThanOrEqualTo(Duration.ofSeconds(2)));
    }

    @Test
    void slice4_aRefusedRequestNamesEachFieldAndDoesNothing() {
        var wrong = marketplace(UUID.randomUUID(), 10_001, -1).toBuilder()
                .setMarketplaceId("shop")
                .build();

        assertThat(fields(() -> harness.asOperator().registerMarketplace(wrong)))
                .containsExactly("marketplace_id", "fee_rule.rate_bps", "fee_rule.fixed_minor");
        assertThat(fields(() -> harness.asOperator()
                        .registerMarketplace(RegisterMarketplaceRequest.newBuilder()
                                .setMarketplaceId(UUID.randomUUID().toString())
                                .build())))
                .containsExactly("fee_rule");
        assertFails(
                () -> harness.asMarketplace(UUID.randomUUID())
                        .registerSeller(seller(UUID.randomUUID()).toBuilder()
                                .setSellerId("")
                                .build()),
                Status.Code.INVALID_ARGUMENT,
                "VALIDATION_FAILED");
        assertThat(harness.ledger.calls).isEmpty();
    }

    @Test
    void slice4_aSellerOfAnUnregisteredMarketplaceIsRefusedBeforeTheLedger() {
        var id = UUID.randomUUID();

        assertFails(
                () -> harness.asMarketplace(UUID.randomUUID()).registerSeller(seller(id)),
                Status.Code.FAILED_PRECONDITION,
                "INVALID_STATE");

        assertThat(harness.ledger.calls).isEmpty();
        assertThat(walletOf(id)).isNull();
    }

    @Test
    void slice4_aSellerGetsTwoAccountsInTheNameOfTheTokensMarketplace() {
        var shop = UUID.randomUUID();
        var id = UUID.randomUUID();
        register(shop);

        harness.asMarketplace(shop).registerSeller(seller(id));

        assertThat(harness.ledger.calls)
                .extracting(call -> call.request().getIdempotencyKey())
                .containsExactly("seller:" + id + ":SELLER_PENDING", "seller:" + id + ":SELLER_AVAILABLE");
        assertThat(harness.ledger.calls).allSatisfy(call -> {
            assertThat(call.request().getOwnerRef()).isEqualTo(id.toString());
            assertThat(call.request().getMarketplaceId()).isEqualTo(shop.toString());
            assertThat(call.claims().subject()).isEqualTo("key-1");
            assertThat(call.claims().role()).isEqualTo("marketplace_api");
            assertThat(call.claims().marketplaceId()).isEqualTo(Optional.of(shop));
        });
        var opened = harness.ledger.accounts();
        assertThat(harness.query("SELECT concat_ws(' ', marketplace_id, pending_account_id, available_account_id)"
                        + " FROM payments.seller_wallets WHERE seller_id = '" + id + "'"))
                .isEqualTo(String.join(
                        " ",
                        shop.toString(),
                        opened.get("seller:" + id + ":SELLER_PENDING"),
                        opened.get("seller:" + id + ":SELLER_AVAILABLE")));

        var confirmed = confirmedAt("seller_wallets", "seller_id", id);
        harness.ledger.calls.clear();
        harness.asMarketplace(shop).registerSeller(seller(id));

        assertThat(harness.ledger.calls).isEmpty();
        assertThat(confirmedAt("seller_wallets", "seller_id", id)).isGreaterThan(confirmed);
    }

    @Test
    void slice4_anotherMarketplacesSellerIsNotFoundAndNotChanged() {
        var shop = UUID.randomUUID();
        var other = UUID.randomUUID();
        var id = UUID.randomUUID();
        register(shop);
        register(other);
        harness.asMarketplace(shop).registerSeller(seller(id));
        var stored = walletOf(id);

        assertFails(() -> harness.asMarketplace(other).registerSeller(seller(id)), Status.Code.NOT_FOUND, "NOT_FOUND");

        assertThat(walletOf(id)).isEqualTo(stored);
    }

    // The ledger refuses such a key first. The database must refuse it too, should the ledger not.
    @Test
    void slice4_aWalletOfAnotherMarketplaceIsNotTakenOverEvenWhenTheLedgerAllowsIt() {
        var id = UUID.randomUUID();
        var other = UUID.randomUUID();
        var shop = UUID.randomUUID();
        register(shop);
        register(other);
        harness.asMarketplace(shop).registerSeller(seller(id));
        var stored = walletOf(id);
        try (var forgetful = new FakeLedger();
                var payments = PaymentsUnderTest.serve(harness.database, forgetful, java.util.List.of())) {
            var channel = PaymentsUnderTest.channel(payments);
            try {
                var stub = dev.atlas.contracts.payments.v1.PaymentsServiceGrpc.newBlockingStub(channel)
                        .withDeadlineAfter(30, TimeUnit.SECONDS)
                        .withInterceptors(TestTokens.bearer(TestTokens.from("edge-api")
                                .marketplace(other)
                                .claim("role", "marketplace_api")
                                .sign()));

                assertFails(() -> stub.registerSeller(seller(id)), Status.Code.NOT_FOUND, "NOT_FOUND");
            } finally {
                channel.shutdownNow();
            }
        }
        assertThat(walletOf(id)).isEqualTo(stored);
    }

    @Test
    void slice4_theMethodsOfLaterSlicesAreNotThereYet() {
        assertFails(
                () -> harness.asMarketplace(UUID.randomUUID())
                        .getPayment(dev.atlas.contracts.payments.v1.GetPaymentRequest.getDefaultInstance()),
                Status.Code.UNIMPLEMENTED,
                null);
    }

    private static void register(UUID shop) {
        harness.asOperator().registerMarketplace(marketplace(shop, 1, 1));
        harness.ledger.calls.clear();
    }

    private static String feeRule(UUID shop) {
        return harness.query("SELECT concat_ws(' ', rate_bps, fixed_minor) FROM payments.fee_rules"
                + " WHERE marketplace_id = '" + shop + "'");
    }

    private static String walletOf(UUID seller) {
        return harness.query("SELECT concat_ws(' ', marketplace_id, pending_account_id, available_account_id)"
                + " FROM payments.seller_wallets WHERE seller_id = '" + seller + "'");
    }

    private static String confirmedAt(String table, String column, UUID id) {
        return harness.query("SELECT extract(epoch FROM confirmed_at)::text FROM payments." + table + " WHERE " + column
                + " = '" + id + "'");
    }
}
