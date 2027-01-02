package dev.atlas.ledger.application;

import java.time.Instant;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Makes the ledger's ids, as UUID version 7: 48 bits of Unix milliseconds, then random bits. The journal is partitioned
 * by month on the entry id, so the instant given here decides the partition.
 */
public final class UuidV7 {

    private final RandomGenerator random;

    public UuidV7(RandomGenerator random) {
        this.random = random;
    }

    public UUID at(Instant instant) {
        long high = (instant.toEpochMilli() << 16) | 0x7000L | (random.nextLong() & 0x0fffL);
        long low = (random.nextLong() >>> 2) | Long.MIN_VALUE;
        return new UUID(high, low);
    }
}
