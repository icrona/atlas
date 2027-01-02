package dev.atlas.ledger.adapter.in.grpc;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.domain.Caller;
import java.util.Optional;
import java.util.Set;

/**
 * Who may call which method with which scope (architecture, section 3.2). What is not named here is refused, a new
 * method too. The one rule that depends on the request, the accounts that {@code recon} may read, is in the use cases.
 */
final class AllowList {

    // The role of a call that a service starts itself.
    private static final String SERVICE = "service";
    private static final Set<String> OPERATOR_ROLES = Set.of("ops_viewer", "ops_agent", "ops_admin");
    // The five console roles, and the role of a call made with an API key: what a user's call can carry.
    private static final Set<String> USER_ROLES = Set.of(
            "ops_viewer", "ops_agent", "ops_admin", "marketplace_viewer", "marketplace_admin", "marketplace_api");

    private static final String POST_ENTRY =
            LedgerServiceGrpc.getPostEntryMethod().getFullMethodName();
    private static final String OPEN_ACCOUNT =
            LedgerServiceGrpc.getOpenAccountMethod().getFullMethodName();
    private static final String GET_BALANCE =
            LedgerServiceGrpc.getGetBalanceMethod().getFullMethodName();
    private static final String LIST_ENTRIES =
            LedgerServiceGrpc.getListEntriesMethod().getFullMethodName();
    private static final String LIST_ACCOUNTS =
            LedgerServiceGrpc.getListAccountsMethod().getFullMethodName();
    private static final String TRIAL_BALANCE =
            LedgerServiceGrpc.getTrialBalanceMethod().getFullMethodName();

    private AllowList() {}

    /** The caller as the application knows it, or empty when the method is not for this token. */
    static Optional<Caller> admit(String method, TokenIdentity token) {
        boolean platform = token.marketplaceId().isEmpty();
        boolean allowed = switch (token.issuer()) {
            case Caller.PAYMENTS ->
                (SERVICE.equals(token.role()) || USER_ROLES.contains(token.role()))
                        && (method.equals(POST_ENTRY) || method.equals(OPEN_ACCOUNT));
            case Caller.RECON ->
                SERVICE.equals(token.role()) && platform && (method.equals(GET_BALANCE) || method.equals(LIST_ENTRIES));
            case Caller.EDGE_API -> edgeApi(method, platform, token.role());
            default -> false;
        };
        return allowed ? Optional.of(new Caller(token.issuer(), token.marketplaceId())) : Optional.empty();
    }

    // Queries only. Platform scope is for operators, and the trial balance has no narrower one.
    private static boolean edgeApi(String method, boolean platform, String role) {
        if (!(platform ? OPERATOR_ROLES : USER_ROLES).contains(role)) {
            return false;
        }
        return method.equals(GET_BALANCE)
                || method.equals(LIST_ENTRIES)
                || method.equals(LIST_ACCOUNTS)
                || platform && method.equals(TRIAL_BALANCE);
    }
}
