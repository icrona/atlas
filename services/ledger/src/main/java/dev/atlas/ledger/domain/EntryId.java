package dev.atlas.ledger.domain;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The id of a journal entry. The ledger makes it, as a UUID version 7. Ordered as unsigned bytes, which is how
 * PostgreSQL orders a {@code uuid}; {@link UUID#compareTo} is signed.
 */
public record EntryId(UUID value) implements Comparable<EntryId> {

    // rand_b: the bits of the low half under the variant.
    private static final int RAND_B_BITS = 62;
    private static final long RAND_B = (1L << RAND_B_BITS) - 1;
    private static final long VARIANT = Long.MIN_VALUE;
    private static final long VERSION = 0x7000L;
    // rand_a: the bits of the high half under the version.
    private static final long RAND_A = 0x0FFFL;

    public EntryId {
        Objects.requireNonNull(value, "value");
    }

    public static EntryId parse(String text) {
        return new EntryId(CanonicalUuid.parse(text, "An entry id"));
    }

    /**
     * This id if it is above {@code floor}, and otherwise an id just above the floor. The floor is the last entry of the
     * accounts that an entry touches, so that a reader who pages by account misses none even when the clock that made
     * this id has stepped back (system design, section 3).
     *
     * <p>The id above the floor keeps the floor's time and counts on through {@code rand_a} and {@code rand_b} as one
     * number, into the time when they are full. The step is not one: two entries on different accounts can have the same
     * floor, and would then get one id. It is taken from the random bits of this id.
     *
     * @throws IllegalStateException if the floor is not a UUID version 7, or no UUID version 7 is above it
     */
    public EntryId above(Optional<EntryId> floor) {
        if (floor.isEmpty() || compareTo(floor.get()) > 0) {
            return this;
        }
        var below = floor.get().value;
        if (below.version() != 7 || below.variant() != 2) {
            throw new IllegalStateException("The last entry id is not a UUID version 7: " + below);
        }
        long step = 1 + (value.getLeastSignificantBits() & 0xFFFF_FFFFL);
        // Below 2^63, so the carry is the bit above rand_b.
        long low = (below.getLeastSignificantBits() & RAND_B) + step;
        // The 48 bits of time and the 12 of rand_a, without the version between them.
        long high = (((below.getMostSignificantBits() >>> 16) << 12) | (below.getMostSignificantBits() & RAND_A))
                + (low >>> RAND_B_BITS);
        if (high >>> 60 != 0) {
            throw new IllegalStateException("No UUID version 7 is above " + below);
        }
        return new EntryId(new UUID(((high >>> 12) << 16) | VERSION | (high & RAND_A), VARIANT | (low & RAND_B)));
    }

    @Override
    public int compareTo(EntryId other) {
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
