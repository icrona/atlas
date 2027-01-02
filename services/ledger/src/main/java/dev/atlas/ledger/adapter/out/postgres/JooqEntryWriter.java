package dev.atlas.ledger.adapter.out.postgres;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.inline;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.selectCount;

import dev.atlas.ledger.application.port.out.EntryWriter;
import java.util.ArrayList;
import org.jooq.CommonTableExpression;
import org.jooq.DSLContext;
import org.jooq.Field;

/**
 * Writes a posted entry as one statement of data-modifying common table expressions, so that the accounts are held for
 * one round trip instead of one for each table.
 */
final class JooqEntryWriter implements EntryWriter {

    private final DSLContext sql;

    JooqEntryWriter(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public void write(EntryWrite write) {
        var entry = write.entry();
        var balances = name("balances").as(JooqAccountRepository.updateBalances(sql, write.accounts(), entry.id()));
        var writes = new ArrayList<CommonTableExpression<?>>();
        // The order of this list is the order in which PostgreSQL takes the table locks of the statement:
        // accounts, then the journal. Making a month takes them in the same order (V5), so keep it, or the two
        // can deadlock. PostingLockTest holds it in place.
        writes.add(balances);
        writes.add(name("entry").as(JooqJournalStore.insertEntry(sql, entry, write.hash(), write.traceparent())));
        writes.add(name("lines").as(JooqJournalStore.insertPostings(sql, entry, write.postingIds())));
        if (entry.kind().isReversal()) {
            var reversed = entry.reversesEntryId().orElseThrow();
            writes.add(name("reversed").as(JooqJournalStore.insertReversed(sql, reversed)));
        }
        var net = write.bankMovement()
                .map(movement -> name("net").as(JooqBankMovementRepository.updateNet(sql, movement)));
        net.ifPresent(writes::add);
        writes.add(name("answer").as(JooqAnswerStore.insert(sql, write.answer())));
        writes.add(name("event").as(JooqOutbox.insert(sql, write.event(), entry, write.traceparent())));

        Field<Integer> changedBalances = field(selectCount().from(balances));
        Field<Integer> changedNets =
                net.map(changed -> field(selectCount().from(changed))).orElseGet(() -> inline(0));
        var changed = sql.with(writes.toArray(CommonTableExpression[]::new))
                .select(changedBalances, changedNets)
                .fetchSingle();
        // Anything else means a balance or a net is not what the entry says. Thrown, so that nothing of it stays.
        if (changed.value1() != write.accounts().size()) {
            throw new IllegalStateException("A balance update did not change exactly one account");
        }
        if (net.isPresent() && changed.value2() != 1) {
            throw new IllegalStateException("The net of a bank reference was not updated exactly once");
        }
    }
}
