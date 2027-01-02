package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.BANK_MOVEMENTS;

import dev.atlas.ledger.application.port.out.BankMovementRepository;
import dev.atlas.ledger.domain.BankMovement;
import org.jooq.DSLContext;

final class JooqBankMovementRepository implements BankMovementRepository {

    private final DSLContext sql;

    JooqBankMovementRepository(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public long lockNet(String bankReference) {
        // The platform role cannot delete, so a savepoint is what can take a new row back.
        sql.execute("SAVEPOINT bank_net");
        // Another transaction inserting the same reference makes this wait until that one ends.
        sql.insertInto(BANK_MOVEMENTS)
                .set(BANK_MOVEMENTS.BANK_REFERENCE, bankReference)
                .set(BANK_MOVEMENTS.NET_MINOR, 0L)
                .onConflictDoNothing()
                .execute();
        // Redundant for the entries of today: a net is what entries moved on the one BANK_SAFEGUARDING account, so all
        // that reach this row hold that account's lock already. It stays because the net rule must not depend on that.
        // A hot-account design that drops the account's row lock (system design, "The hot account") leaves this lock as
        // the only thing between two recordings of one reference. JooqBankMovementLockTest holds it in place.
        return sql.select(BANK_MOVEMENTS.NET_MINOR)
                .from(BANK_MOVEMENTS)
                .where(BANK_MOVEMENTS.BANK_REFERENCE.eq(bankReference))
                .forUpdate()
                .fetchSingle()
                .value1();
    }

    @Override
    public void undoLock() {
        sql.execute("ROLLBACK TO SAVEPOINT bank_net");
    }

    @Override
    public void save(BankMovement movement) {
        int updated = sql.update(BANK_MOVEMENTS)
                .set(BANK_MOVEMENTS.NET_MINOR, movement.netMinor())
                .where(BANK_MOVEMENTS.BANK_REFERENCE.eq(movement.bankReference()))
                .execute();
        if (updated != 1) {
            throw new IllegalStateException("The net of a bank reference was not updated exactly once");
        }
    }
}
