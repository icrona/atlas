package dev.atlas.payments.domain;

/** A marketplace's commission: a rate in basis points, where 100 is 1 percent, and a fixed amount in cents. */
public record FeeRule(int rateBps, long fixedMinor) {

    /** The whole amount. The largest payment times this still fits in 64 bits. */
    public static final int MAX_RATE_BPS = 10_000;

    public FeeRule {
        if (!isRate(rateBps)) {
            throw new IllegalArgumentException("A rate is from 0 to " + MAX_RATE_BPS + " basis points");
        }
        if (!isFixedAmount(fixedMinor)) {
            throw new IllegalArgumentException("A fixed amount is not below zero");
        }
    }

    public static boolean isRate(int rateBps) {
        return rateBps >= 0 && rateBps <= MAX_RATE_BPS;
    }

    public static boolean isFixedAmount(long fixedMinor) {
        return fixedMinor >= 0;
    }
}
