package dev.atlas.ledger.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Ordered as unsigned bytes, which is how PostgreSQL orders a {@code uuid}. {@link UUID#compareTo} compares signed
 * halves and gives another order, and two lock orders are a deadlock.
 */
public record AccountId(UUID value) implements Comparable<AccountId> {

    public AccountId {
        Objects.requireNonNull(value, "value");
    }

    public static AccountId parse(String text) {
        return new AccountId(CanonicalUuid.parse(text, "An account id"));
    }

    @Override
    public int compareTo(AccountId other) {
        int high = Long.compareUnsigned(value.getMostSignificantBits(), other.value.getMostSignificantBits());
        return high != 0
                ? high
                : Long.compareUnsigned(value.getLeastSignificantBits(), other.value.getLeastSignificantBits());
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
