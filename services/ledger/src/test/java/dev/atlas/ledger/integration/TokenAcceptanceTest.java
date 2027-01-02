package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static dev.atlas.ledger.integration.PostingHarness.opening;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.Account;
import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc.LedgerServiceBlockingStub;
import dev.atlas.contracts.ledger.v1.ListAccountsRequest;
import dev.atlas.contracts.ledger.v1.ListEntriesRequest;
import dev.atlas.contracts.ledger.v1.TrialBalanceRequest;
import io.grpc.Status;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Acceptance test 10 of milestone 2, over gRPC against the running service. */
class TokenAcceptanceTest {

    private static PostingHarness harness;
    private static final UUID SHOP = UUID.randomUUID();
    private static final UUID OTHER_SHOP = UUID.randomUUID();
    private static String mine;
    private static String theirs;

    @BeforeAll
    static void start() {
        // Reflection is off by default. It is on here, to show that it is refused when somebody turns it on.
        harness = PostingHarness.startWith("--spring.grpc.server.reflection.enabled=true");
        mine = harness.funded(SHOP, "SELLER_PENDING", 100);
        theirs = harness.funded(OTHER_SHOP, "SELLER_PENDING", 100);
    }

    @AfterAll
    static void stop() {
        if (harness != null) {
            harness.close();
        }
    }

    @Test
    void aCallWithoutATokenIsRefusedByEveryMethod() {
        var before = harness.written();

        everyMethod().forEach(call -> assertUnauthenticated(() -> call.accept(harness.stubWith(null))));

        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void aBadSignatureIsRefused() {
        var anothersKey = TestTokens.from("payments")
                .signedWith(TestTokens.keyOf("edge-api"))
                .sign();
        var changed = TestTokens.from("edge-api").sign().split("\\.");
        changed[1] =
                TestTokens.from("edge-api").claim("sub", "someone-else").sign().split("\\.")[1];

        assertPostingUnauthenticated(anothersKey);
        assertReadUnauthenticated(String.join(".", changed));
        assertReadUnauthenticated("not.a.token");
    }

    @Test
    void anExpiredTokenIsRefused() {
        var now = Instant.now();

        assertPostingUnauthenticated(TestTokens.from("payments")
                .times(now.minusSeconds(120), now.minusSeconds(60))
                .sign());
    }

    @Test
    void aTokenThatIsNotValidYetIsRefused() {
        var later = Instant.now().plusSeconds(60);

        assertPostingUnauthenticated(
                TestTokens.from("payments").times(later, later.plusSeconds(60)).sign());
    }

    @Test
    void aTokenThatLivesLongerThanAMinuteIsRefused() {
        var now = Instant.now();

        assertPostingUnauthenticated(
                TestTokens.from("payments").times(now, now.plusSeconds(61)).sign());
    }

    @Test
    void theWrongAudienceIsRefused() {
        assertPostingUnauthenticated(
                TestTokens.from("payments").claim("aud", "payments").sign());
    }

    @Test
    void anUnknownIssuerIsRefused() {
        assertPostingUnauthenticated(TestTokens.from("webhook-dispatcher")
                .signedWith(TestTokens.keyOf("payments"))
                .sign());
    }

    @Test
    void anUnsignedTokenIsRefused() {
        assertPostingUnauthenticated(TestTokens.from("payments").unsigned());
    }

    @Test
    void edgeApiMayNotPostOrOpenAnAccount() {
        var before = harness.written();
        var edge = harness.stubWith(TestTokens.from("edge-api").sign());

        assertForbidden(() -> edge.postEntry(payin(SHOP, mine, 1, reference())));
        assertForbidden(() -> edge.openAccount(opening("account:" + UUID.randomUUID(), SHOP, "SELLER_PENDING")));

        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void paymentsMayNotQuery() {
        var payments = harness.stubWith(TestTokens.from("payments").sign());

        assertForbidden(() -> payments.getBalance(LedgerUnderTest.balanceOf(mine)));
        assertForbidden(() -> payments.listEntries(ListEntriesRequest.getDefaultInstance()));
        assertForbidden(() -> payments.trialBalance(TrialBalanceRequest.getDefaultInstance()));
    }

    @Test
    void reconReadsSuspenseAndTheBankPostingsAndNothingElse() {
        var recon = harness.stubWith(TestTokens.from("recon").sign());

        assertThat(recon.getBalance(LedgerUnderTest.balanceOf(SUSPENSE)).getType())
                .isEqualTo("SUSPENSE");
        assertThat(recon.listEntries(entriesOf(BANK)).getEntriesList()).hasSizeGreaterThanOrEqualTo(2);

        assertForbidden(() -> recon.listEntries(entriesOf(mine)));
        assertForbidden(() -> recon.listEntries(entriesOf(SUSPENSE)));
        assertForbidden(() -> recon.listEntries(ListEntriesRequest.getDefaultInstance()));
        assertForbidden(() -> recon.getBalance(LedgerUnderTest.balanceOf(BANK)));
        assertForbidden(() -> recon.trialBalance(TrialBalanceRequest.getDefaultInstance()));
        assertForbidden(() -> recon.postEntry(payin(SHOP, mine, 1, reference())));
        var ofOneShop =
                harness.stubWith(TestTokens.from("recon").marketplace(SHOP).sign());
        assertForbidden(() -> ofOneShop.listEntries(entriesOf(BANK)));
    }

    @Test
    void aTenantTokenSeesItsOwnMarketplaceOnly() {
        var tenant = harness.stubWith(TestTokens.from("edge-api")
                .marketplace(SHOP)
                .claim("role", "marketplace_api")
                .sign());

        assertThat(tenant.getBalance(LedgerUnderTest.balanceOf(mine))
                        .getBalance()
                        .getAmountMinor())
                .isEqualTo(100);
        assertFails(() -> tenant.getBalance(LedgerUnderTest.balanceOf(theirs)), Status.Code.NOT_FOUND, "NOT_FOUND");
        assertThat(tenant.listEntries(entriesOf(theirs)).getEntriesList()).isEmpty();
        assertThat(tenant.listEntries(ListEntriesRequest.getDefaultInstance()).getEntriesList())
                .extracting(Entry::getMarketplaceId)
                .containsOnly(SHOP.toString());
        assertForbidden(() -> tenant.trialBalance(TrialBalanceRequest.getDefaultInstance()));
    }

    // Milestone 3a-1, slice 1.
    @Test
    void m3a1Slice1ListAccountsIsForEdgeApiAndHidesOtherMarketplaces() {
        var tenant = harness.stubWith(TestTokens.from("edge-api")
                .marketplace(SHOP)
                .claim("role", "marketplace_api")
                .sign());
        var ofTheirOwner =
                ListAccountsRequest.newBuilder().setOwnerRef("owner-1").build();

        assertThat(tenant.listAccounts(ofTheirOwner).getAccountsList())
                .isNotEmpty()
                .extracting(Account::getMarketplaceId)
                .containsOnly(SHOP.toString());
        var operator = harness.stubWith(TestTokens.from("edge-api").sign());
        assertThat(operator.listAccounts(ofTheirOwner).getAccountsList())
                .extracting(Account::getId)
                .contains(mine, theirs);

        var payments = harness.stubWith(TestTokens.from("payments").sign());
        assertForbidden(() -> payments.listAccounts(ofTheirOwner));
        var recon = harness.stubWith(TestTokens.from("recon").sign());
        assertForbidden(() -> recon.listAccounts(ofTheirOwner));
    }

    @Test
    void platformScopeOfEdgeApiIsForOperators() {
        var notAnOperator = harness.stubWith(
                TestTokens.from("edge-api").claim("role", "marketplace_api").sign());

        assertForbidden(() -> notAnOperator.getBalance(LedgerUnderTest.balanceOf(mine)));
    }

    @Test
    void aTenantTokenOfPaymentsPostsForItsOwnMarketplaceOnly() {
        var payments =
                harness.stubWith(TestTokens.from("payments").marketplace(SHOP).sign());
        var before = harness.written();

        assertForbidden(() -> payments.postEntry(payin(OTHER_SHOP, theirs, 1, reference())));
        assertForbidden(
                () -> payments.openAccount(opening("account:" + UUID.randomUUID(), OTHER_SHOP, "SELLER_PENDING")));

        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void aMarketplaceTokenMayNotPostAnEntryThatNamesNoMarketplace() {
        var onPlatformAccounts = PostingHarness.request(
                        "unmatched", null, PostingHarness.debit(BANK, 1), PostingHarness.credit(SUSPENSE, 1))
                .setBankReference(reference())
                .build();
        var before = harness.written();

        assertForbidden(() -> harness.stubWith(
                        TestTokens.from("payments").marketplace(SHOP).sign())
                .postEntry(onPlatformAccounts));
        assertThat(harness.written()).isEqualTo(before);

        var posted = harness.stubWith(TestTokens.from("payments").sign()).postEntry(onPlatformAccounts);
        assertThat(posted.hasEntry()).isTrue();
    }

    // It lists the API, so it needs a token like the rest, and no caller is allowed it.
    @Test
    void theReflectionServiceIsRefused() throws Exception {
        assertThat(reflect(null)).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(reflect(TestTokens.from("edge-api").sign())).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    private static Status.Code reflect(String token) throws Exception {
        var channel = LedgerUnderTest.channel(harness.ledger);
        try {
            var stub = ServerReflectionGrpc.newStub(channel);
            if (token != null) {
                stub = stub.withInterceptors(TestTokens.bearer(token));
            }
            var outcome = new CompletableFuture<Status.Code>();
            var requests = stub.serverReflectionInfo(new StreamObserver<ServerReflectionResponse>() {
                @Override
                public void onNext(ServerReflectionResponse value) {
                    outcome.complete(Status.Code.OK);
                }

                @Override
                public void onError(Throwable failure) {
                    outcome.complete(Status.fromThrowable(failure).getCode());
                }

                @Override
                public void onCompleted() {
                    outcome.complete(Status.Code.OK);
                }
            });
            requests.onNext(
                    ServerReflectionRequest.newBuilder().setListServices("").build());
            return outcome.get(30, TimeUnit.SECONDS);
        } finally {
            channel.shutdownNow();
        }
    }

    private static List<Consumer<LedgerServiceBlockingStub>> everyMethod() {
        var calls = new ArrayList<Consumer<LedgerServiceBlockingStub>>();
        calls.add(stub -> stub.postEntry(payin(SHOP, mine, 1, reference())));
        calls.add(stub -> stub.openAccount(opening("account:" + UUID.randomUUID(), SHOP, "SELLER_PENDING")));
        calls.add(stub -> stub.getBalance(LedgerUnderTest.balanceOf(mine)));
        calls.add(stub -> stub.listAccounts(ListAccountsRequest.getDefaultInstance()));
        calls.add(stub -> stub.listEntries(ListEntriesRequest.getDefaultInstance()));
        calls.add(stub -> stub.trialBalance(TrialBalanceRequest.getDefaultInstance()));
        return calls;
    }

    private static ListEntriesRequest entriesOf(String account) {
        return ListEntriesRequest.newBuilder().setAccountId(account).build();
    }

    private static void assertPostingUnauthenticated(String token) {
        var before = harness.written();
        assertUnauthenticated(() -> harness.stubWith(token).postEntry(payin(SHOP, mine, 1, reference())));
        assertThat(harness.written()).isEqualTo(before);
    }

    private static void assertReadUnauthenticated(String token) {
        assertUnauthenticated(() -> harness.stubWith(token).getBalance(LedgerUnderTest.balanceOf(mine)));
    }

    private static void assertUnauthenticated(Runnable call) {
        assertFails(call, Status.Code.UNAUTHENTICATED, "INVALID_TOKEN");
    }

    private static void assertForbidden(Runnable call) {
        assertFails(call, Status.Code.PERMISSION_DENIED, "FORBIDDEN");
    }
}
