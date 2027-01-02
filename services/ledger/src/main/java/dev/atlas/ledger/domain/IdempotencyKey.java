package dev.atlas.ledger.domain;

/** A caller-chosen name for one instruction. The same key always produces the same single effect. */
public record IdempotencyKey(String value) {

    public IdempotencyKey {
        if (value == null || value.isBlank() || !Text.isStorable(value)) {
            throw new InvalidEntryException("An idempotency key is text that is not blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
