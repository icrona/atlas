package dev.atlas.ledger.domain;

import java.util.Objects;
import java.util.Optional;

/** Who asks, as the internal token says. No marketplace means platform scope. */
public record Caller(String service, Optional<MarketplaceId> marketplaceId) {

    /** The only service that posts entries. */
    public static final String PAYMENTS = "payments";

    public Caller {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(marketplaceId, "marketplaceId");
    }

    public static Caller platform(String service) {
        return new Caller(service, Optional.empty());
    }

    public static Caller marketplace(String service, MarketplaceId marketplaceId) {
        return new Caller(service, Optional.of(marketplaceId));
    }
}
