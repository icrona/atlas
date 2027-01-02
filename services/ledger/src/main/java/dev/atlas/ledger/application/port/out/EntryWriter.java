package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AnswerRow;
import dev.atlas.ledger.domain.BankMovement;
import dev.atlas.ledger.domain.EntryPosted;
import dev.atlas.ledger.domain.RequestHash;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Outbound port: writes everything a posted entry leaves behind. It is one operation because the accounts are locked
 * while it runs, so the store can take it as a whole and answer once.
 */
public interface EntryWriter {

    /**
     * Writes the new balances, the entry with its postings, the new net of the bank reference, the key's answer, the
     * event and, for a reversal, that the entry it points at is reversed. Fails, so that nothing stays, unless each
     * balance and the net were updated exactly once.
     */
    void write(EntryWrite write);

    /**
     * {@code accounts} are the locked accounts with their new balances: each also gets the entry as its last one.
     * {@code postingIds} has one id for each posting of the entry, in the same order. {@code bankMovement} is empty for
     * an entry that does not move a bank reference's net.
     */
    record EntryWrite(
            List<Account> accounts,
            RecordedEntry entry,
            List<UUID> postingIds,
            RequestHash hash,
            Optional<BankMovement> bankMovement,
            AnswerRow answer,
            EntryPosted event,
            Optional<String> traceparent) {}
}
