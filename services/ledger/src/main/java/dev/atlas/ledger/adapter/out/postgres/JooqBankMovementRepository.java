package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.BANK_MOVEMENTS;

import dev.atlas.ledger.application.port.out.BankMovementRepository;
import dev.atlas.ledger.domain.BankMovement;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.ResultQuery;

final class JooqBankMovementRepository implements BankMovementRepository {

    private final DSLContext sql;

    JooqBankMovementRepository(DSLContext sql) {
        this.sql = sql;
    }

    // The savepoint and the statement that adds or locks the row go to the database in one round trip: the accounts are
    // locked here, and every round trip adds to the time they are held. The update that changes nothing locks the row
    // that is there and returns it. A row that another transaction is inserting makes this wait until that one ends.
    // The platform role cannot delete, so a savepoint is what can take a new row back.
    //
    // For a reference that is there, the update that changes nothing writes a new row version, and the old one stays
    // dead until vacuum. That is accepted: only a correction, or a recording after one, meets such a row, and both are
    // rare. A pay-in brings a new reference.
    //
    // The lock is redundant for the entries of today: a net is what entries moved on the one BANK_SAFEGUARDING account,
    // so all that reach this row hold that account's lock already. It stays because the net rule must not depend on
    // that. A hot-account design that drops the account's row lock (system design, "The hot account") leaves this lock
    // as the only thing between two recordings of one reference. JooqBankMovementLockTest holds it in place.
    private static final String LOCK_NET = """
            SAVEPOINT bank_net;
            INSERT INTO ledger.bank_movements AS movement (bank_reference, net_minor)
            VALUES (?, 0)
            ON CONFLICT (bank_reference) DO UPDATE SET net_minor = movement.net_minor
            RETURNING net_minor""";

    @Override
    public long lockNet(String bankReference) {
        // The first result is the savepoint's, which has no rows.
        return sql.fetchMany(LOCK_NET, bankReference).stream()
                .flatMap(rows -> rows.stream())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("The row of a bank reference was not returned"))
                .get(0, Long.class);
    }

    @Override
    public void undoLock() {
        sql.execute("ROLLBACK TO SAVEPOINT bank_net");
    }

    static ResultQuery<Record1<String>> updateNet(DSLContext sql, BankMovement movement) {
        return sql.update(BANK_MOVEMENTS)
                .set(BANK_MOVEMENTS.NET_MINOR, movement.netMinor())
                .where(BANK_MOVEMENTS.BANK_REFERENCE.eq(movement.bankReference()))
                .returningResult(BANK_MOVEMENTS.BANK_REFERENCE);
    }
}
