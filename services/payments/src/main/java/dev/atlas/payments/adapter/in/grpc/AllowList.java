package dev.atlas.payments.adapter.in.grpc;

import dev.atlas.contracts.payments.v1.PaymentsServiceGrpc;
import dev.atlas.payments.domain.Caller;
import io.grpc.MethodDescriptor;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Who may call which method with which scope (architecture, section 3.2, and the methods of the contract). What is not
 * named here is refused, a new method too. The only caller so far is {@code edge-api}: {@code recon} arrives in
 * milestone 4.
 */
final class AllowList {

    private enum Scope {
        MARKETPLACE,
        PLATFORM
    }

    private record Rule(Scope scope, Set<String> roles) {}

    private static final Rule COMMAND = new Rule(Scope.MARKETPLACE, Set.of("marketplace_api"));
    private static final Rule READ =
            new Rule(Scope.MARKETPLACE, Set.of("marketplace_api", "marketplace_viewer", "marketplace_admin"));

    private static final Map<String, Rule> EDGE_API = Map.of(
            // "service": the job of edge-api that finishes a PENDING marketplace.
            name(PaymentsServiceGrpc.getRegisterMarketplaceMethod()),
            new Rule(Scope.PLATFORM, Set.of("ops_admin", "service")),
            name(PaymentsServiceGrpc.getRegisterSellerMethod()),
            COMMAND,
            name(PaymentsServiceGrpc.getCreatePaymentMethod()),
            COMMAND,
            name(PaymentsServiceGrpc.getReleasePaymentMethod()),
            COMMAND,
            name(PaymentsServiceGrpc.getGetPaymentMethod()),
            READ,
            name(PaymentsServiceGrpc.getListPaymentsMethod()),
            READ,
            // "service": a call from the bank.
            name(PaymentsServiceGrpc.getIngestBankCreditMethod()),
            new Rule(Scope.PLATFORM, Set.of("service")),
            name(PaymentsServiceGrpc.getAssignBankCreditMethod()),
            new Rule(Scope.PLATFORM, Set.of("ops_agent")));

    private AllowList() {}

    /** The caller as the application knows it, or empty when the method is not for this token. */
    static Optional<Caller> admit(String method, TokenIdentity token) {
        var rule = EDGE_API.get(method);
        var scope = token.marketplaceId().isPresent() ? Scope.MARKETPLACE : Scope.PLATFORM;
        if (!Caller.EDGE_API.equals(token.issuer())
                || rule == null
                || rule.scope() != scope
                || !rule.roles().contains(token.role())) {
            return Optional.empty();
        }
        return Optional.of(new Caller(token.issuer(), token.subject(), token.role(), token.marketplaceId()));
    }

    private static String name(MethodDescriptor<?, ?> method) {
        return method.getFullMethodName();
    }
}
