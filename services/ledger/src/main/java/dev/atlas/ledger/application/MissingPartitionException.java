package dev.atlas.ledger.application;

/**
 * The journal has no partition for the month of a new entry's id, so nothing was written. The service is at fault, not
 * the request: the same call works once the partition is there.
 */
public final class MissingPartitionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public MissingPartitionException(Throwable cause) {
        super("The journal has no partition for the month of this entry", cause);
    }
}
