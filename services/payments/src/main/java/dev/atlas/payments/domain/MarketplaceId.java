package dev.atlas.payments.domain;

import java.util.Objects;
import java.util.UUID;

public record MarketplaceId(UUID value) {

    public MarketplaceId {
        Objects.requireNonNull(value, "value");
    }

    public static MarketplaceId parse(String text) {
        return new MarketplaceId(CanonicalUuid.parse(text, "A marketplace id"));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
