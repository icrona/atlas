package dev.atlas.payments.domain;

import java.util.Objects;
import java.util.UUID;

public record SellerId(UUID value) {

    public SellerId {
        Objects.requireNonNull(value, "value");
    }

    public static SellerId parse(String text) {
        return new SellerId(CanonicalUuid.parse(text, "A seller id"));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
