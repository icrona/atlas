package dev.atlas.ledger.domain;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

public record AccountId(UUID value) {

    // UUID.fromString also accepts shortened forms such as "1-1-1-1-1".
    private static final Pattern CANONICAL =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public AccountId {
        Objects.requireNonNull(value, "value");
    }

    public static AccountId parse(String text) {
        if (text == null || !CANONICAL.matcher(text).matches()) {
            throw new IllegalArgumentException("An account id is a UUID");
        }
        return new AccountId(UUID.fromString(text));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
