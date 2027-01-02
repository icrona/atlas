package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.domain.BankMovement;

/** Outbound port: the net of each bank reference. */
public interface BankMovementRepository {

    /** Locks the reference's row, adding it with a net of zero if it is not there, and returns the net. */
    long lockNet(String bankReference);

    /** Takes back the last {@link #lockNet}, with the row if it added one. */
    void undoLock();

    void save(BankMovement movement);
}
