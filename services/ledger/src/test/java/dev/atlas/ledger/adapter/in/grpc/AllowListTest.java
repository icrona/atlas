package dev.atlas.ledger.adapter.in.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.domain.MarketplaceId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AllowListTest {

    // The whole table: method, issuer, scope. The role of edge-api is an operator's for platform scope.
    @Test
    void onlyWhatTheDesignNamesIsAllowed() {
        var allowed = new ArrayList<String>();
        var methods = LedgerServiceGrpc.getServiceDescriptor().getMethods();
        for (var issuer : List.of("edge-api", "payments", "recon", "webhook-dispatcher")) {
            for (var method : methods) {
                for (boolean platform : new boolean[] {true, false}) {
                    var marketplace = platform
                            ? Optional.<MarketplaceId>empty()
                            : Optional.of(new MarketplaceId(UUID.randomUUID()));
                    var role = issuer.equals("recon") ? "service" : "ops_viewer";
                    var token = new TokenIdentity(issuer, "s", role, marketplace);
                    if (AllowList.admit(method.getFullMethodName(), token).isPresent()) {
                        allowed.add(
                                issuer + " " + method.getBareMethodName() + (platform ? " platform" : " marketplace"));
                    }
                }
            }
        }

        assertThat(allowed)
                .containsExactlyInAnyOrder(
                        "edge-api GetBalance platform",
                        "edge-api GetBalance marketplace",
                        "edge-api ListEntries platform",
                        "edge-api ListEntries marketplace",
                        "edge-api ListAccounts platform",
                        "edge-api ListAccounts marketplace",
                        "edge-api TrialBalance platform",
                        "payments PostEntry platform",
                        "payments PostEntry marketplace",
                        "payments OpenAccount platform",
                        "payments OpenAccount marketplace",
                        "recon GetBalance platform",
                        "recon ListEntries platform");
    }

    @Test
    void aServiceCarriesItsOwnRoleOrOneOfAUser() {
        var post = LedgerServiceGrpc.getPostEntryMethod().getFullMethodName();
        var read = LedgerServiceGrpc.getGetBalanceMethod().getFullMethodName();

        for (var role : List.of("service", "marketplace_api", "marketplace_admin", "ops_agent")) {
            assertThat(AllowList.admit(post, new TokenIdentity("payments", "s", role, Optional.empty())))
                    .isPresent();
        }
        assertThat(AllowList.admit(post, new TokenIdentity("payments", "s", "root", Optional.empty())))
                .isEmpty();
        for (var role : List.of("ops_admin", "marketplace_api", "root")) {
            assertThat(AllowList.admit(read, new TokenIdentity("recon", "s", role, Optional.empty())))
                    .isEmpty();
        }
        // edge-api starts no call to the ledger of its own.
        assertThat(AllowList.admit(read, new TokenIdentity("edge-api", "s", "service", Optional.empty())))
                .isEmpty();
    }

    @Test
    void edgeApiNeedsARoleThatFitsTheScope() {
        var method = LedgerServiceGrpc.getGetBalanceMethod().getFullMethodName();
        var shop = Optional.of(new MarketplaceId(UUID.randomUUID()));

        for (var role : List.of("marketplace_viewer", "marketplace_admin", "marketplace_api")) {
            assertThat(AllowList.admit(method, new TokenIdentity("edge-api", "s", role, Optional.empty())))
                    .isEmpty();
            assertThat(AllowList.admit(method, new TokenIdentity("edge-api", "s", role, shop)))
                    .isPresent();
        }
        assertThat(AllowList.admit(method, new TokenIdentity("edge-api", "s", "root", shop)))
                .isEmpty();
    }
}
