package dev.atlas.ledger.domain;

import java.util.Objects;
import java.util.UUID;

/** The id of a journal entry. The ledger makes it, as a UUID version 7. */
public record EntryId(UUID value) {

    public EntryId {
        Objects.requireNonNull(value, "value");
    }

    public static EntryId parse(String text) {
        return new EntryId(CanonicalUuid.parse(text, "An entry id"));
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
