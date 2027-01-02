package dev.atlas.ledger.application;

import java.time.Instant;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Makes the ledger's ids, as UUID version 7: 48 bits of Unix milliseconds, then the part of the millisecond in the 12
 * bits of {@code rand_a}, then random bits (RFC 9562, section 6.2, method 3). So ids made from different microseconds
 * sort in the order of their instants, also within one millisecond. The journal is partitioned by month on the entry
 * id, so the instant given here decides the partition.
 */
public final class UuidV7 {

    private static final long NANOS_PER_MILLI = 1_000_000;

    private final RandomGenerator random;

    public UuidV7(RandomGenerator random) {
        this.random = random;
    }

    public UUID at(Instant instant) {
        // 4096 steps for a millisecond are about a quarter of a microsecond each, finer than the database's clock.
        long fraction = (instant.getNano() % NANOS_PER_MILLI) * 4096 / NANOS_PER_MILLI;
        long high = (instant.toEpochMilli() << 16) | 0x7000L | fraction;
        long low = (random.nextLong() >>> 2) | Long.MIN_VALUE;
        return new UUID(high, low);
    }
}
