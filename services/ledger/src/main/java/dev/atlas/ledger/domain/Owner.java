package dev.atlas.ledger.domain;

import java.util.Objects;

/** Who an account belongs to. */
public sealed interface Owner {

    Owner PLATFORM = new Platform();

    /** The owner was not loaded. Nothing may be posted to such an account. */
    Owner UNKNOWN = new Unknown();

    static Owner of(MarketplaceId marketplaceId) {
        return new Marketplace(marketplaceId);
    }

    record Platform() implements Owner {}

    record Marketplace(MarketplaceId id) implements Owner {
        public Marketplace {
            Objects.requireNonNull(id, "id");
        }
    }

    record Unknown() implements Owner {}
}
