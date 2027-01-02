package dev.atlas.payments.domain;

import java.util.Objects;
import java.util.UUID;

public record AccountId(UUID value) {

    public AccountId {
        Objects.requireNonNull(value, "value");
    }

    public static AccountId parse(String text) {
        return new AccountId(CanonicalUuid.parse(text, "An account id"));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
