package dev.atlas.payments.domain;

import java.util.Objects;
import java.util.Optional;

/**
 * Who asks, as the internal token says: the calling service, the actor and its role. No marketplace means platform
 * scope. Payments passes the subject, the role and the scope on to the ledger.
 */
public record Caller(String service, String subject, String role, Optional<MarketplaceId> marketplaceId) {

    /** The first caller. */
    public static final String EDGE_API = "edge-api";

    public Caller {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(marketplaceId, "marketplaceId");
    }
}
