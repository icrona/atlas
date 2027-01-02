package dev.atlas.ledger.domain;

import java.util.Objects;

/**
 * What {@code bank_movements} holds for a bank reference before a request. Not loading it is not the same as finding
 * nothing: a recording would pass on a net that nobody read.
 */
public sealed interface BankNet {

    /** The row was not read. Enough for an internal entry, and for nothing that touches the bank account. */
    BankNet NOT_LOADED = new NotLoaded();

    record NotLoaded() implements BankNet {}

    /**
     * The net of the reference. Zero when there is no row. {@code reversedBefore} says whether the entry that a reversal
     * points at has been reversed before. It is read under the same lock as the net, so it cannot change before the
     * commit. False for an entry that is not a reversal.
     */
    record Loaded(String bankReference, long netMinor, boolean reversedBefore) implements BankNet {
        public Loaded {
            Objects.requireNonNull(bankReference, "bankReference");
        }
    }
}
