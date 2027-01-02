package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.EntryWriter.EntryWrite;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TraceContext;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.BankNet;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.Decision;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.EntryKind;
import dev.atlas.ledger.domain.JournalEntry;
import dev.atlas.ledger.domain.PostingDecision;
import dev.atlas.ledger.domain.RequestHash;
import dev.atlas.ledger.domain.Stamp;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * How an entry is posted (system design, section 3). Everything after the validation of {@link JournalEntry} runs in one
 * transaction. The order of the locks is the same for every call, so that calls cannot deadlock: the key, then the
 * accounts in ascending id order, then the bank reference.
 */
public final class PostEntryService implements PostEntry {

    private final PlatformUnitOfWork units;
    private final UuidV7 ids;
    private final TraceContext traces;

    public PostEntryService(PlatformUnitOfWork units, UuidV7 ids, TraceContext traces) {
        this.units = units;
        this.ids = ids;
        this.traces = traces;
    }

    @Override
    public PostResult post(Caller caller, JournalEntry entry) {
        // A marketplace's token posts that marketplace's entries only. An entry on platform accounts alone names no
        // marketplace, so it needs platform scope (architecture, section 3.2).
        if (caller.marketplaceId().isPresent() && !caller.marketplaceId().equals(entry.marketplaceId())) {
            throw new RequestRefusedException(Reason.FORBIDDEN, "The entry is not of the token's marketplace");
        }
        var traceparent = traces.traceparent();
        try {
            return units.execute(session -> post(session, caller, entry, traceparent));
        } catch (KeyTakenException e) {
            // The lock on the key makes this unlikely. The unique key is what guarantees one entry: the other
            // transaction has committed, so reading again finds its answer.
            return units.execute(session -> post(session, caller, entry, traceparent));
        }
    }

    private PostResult post(LedgerSession session, Caller caller, JournalEntry entry, Optional<String> traceparent) {
        var answers = session.answers();
        // Two calls with one key run one after the other, and the second finds the answer of the first. The unique key
        // on the answer is not enough for that. Without this lock the second call decides again, on what the first has
        // changed, and the net rule can refuse it before it ever reaches the unique key.
        answers.lockKey(entry.key());
        var stored = answers.find(entry.key());
        var early = PostingDecision.answerWithoutPosting(caller, entry, stored);
        if (early.isPresent()) {
            return repeat(session, entry, early.get());
        }
        // Before any lock and before the decision, so that a wrong pointer never becomes a stored refusal.
        entry.reversesEntryId().ifPresent(id -> checkReversed(session, entry, id));

        var locked = session.accounts().lock(entry.accountsInLockOrder());
        var accounts = locked.accounts();
        var bankNet = lockBankNet(session, entry, accounts);

        // Read from the database once the accounts are locked, so one clock for every instance. The statement that
        // locks them reads it, which saves a round trip under the locks. With no account to lock there is nothing to
        // save, and the decision below refuses the entry.
        var now = locked.lockedAt().orElseGet(session::now);
        // On one account a later commit must have a later id, or a reader who pages by account misses it. The clock can
        // step back, so the id is also kept above the last entry of every locked account.
        var floor = accounts.stream()
                .flatMap(account -> account.lastEntryId().stream())
                .max(Comparator.naturalOrder());
        var stamp = new Stamp(new EntryId(ids.at(now)).above(floor), ids.at(now), now);
        var decision = PostingDecision.decide(caller, entry, accounts, bankNet, stored, stamp);
        return switch (decision) {
            case Decision.Posted posted -> write(session, posted, traceparent);
            case Decision.Refused refused -> {
                // The refusal is the key's answer, and it is all that stays (system design, section 3, step 5).
                if (bankNet instanceof BankNet.Loaded) {
                    session.bankMovements().undoLock();
                }
                answers.insert(refused.answer());
                yield new PostResult.Refused(refused.reason());
            }
            // Thrown, so that the transaction rolls back and nothing stays, the new bank reference row included.
            case Decision.Rejected rejected -> throw refusal(rejected);
            case Decision.Replay replay -> throw new IllegalStateException("No answer was stored: " + replay);
            case Decision.ReplayRefusal replay -> throw new IllegalStateException("No answer was stored: " + replay);
            case Decision.Conflict conflict -> throw new IllegalStateException("No answer was stored: " + conflict);
        };
    }

    // The pointer is what ties a correction to the money it takes back. Without these three, a marketplace could undo
    // another's pay-in out of its own seller's balance, or under another bank reference. Whether the entry was already
    // reversed is not asked here: that answer counts only under the lock on the bank reference.
    private static void checkReversed(LedgerSession session, JournalEntry entry, EntryId id) {
        var reversed = session.journal()
                .findById(id)
                .orElseThrow(
                        () -> new RequestRefusedException(Reason.UNKNOWN_ENTRY, "The entry to reverse is unknown"));
        if (reversed.kind().classification() != EntryKind.Classification.RECORDING) {
            throw invalid("Only a recording can be reversed");
        }
        if (!reversed.bankReference().equals(entry.bankReference())) {
            throw invalid("The reversed entry has another bank reference");
        }
        // An unmatched credit has no marketplace and can be assigned to one later.
        if (reversed.marketplaceId().isPresent() && !reversed.marketplaceId().equals(entry.marketplaceId())) {
            throw invalid("The reversed entry belongs to another marketplace");
        }
    }

    private static RequestRefusedException invalid(String detail) {
        return new RequestRefusedException(Reason.VALIDATION_FAILED, detail);
    }

    // A repeat says "already done", so it first writes and commits: that commit waits for a standby, which by then
    // holds the entry too (system design, "What a commit guarantees").
    private static PostResult repeat(LedgerSession session, JournalEntry entry, Decision early) {
        return switch (early) {
            case Decision.Replay replay -> {
                session.answers().confirm(entry.key());
                yield new PostResult.Accepted(session.journal()
                        .findById(replay.entryId())
                        .orElseThrow(() -> new IllegalStateException("The key's entry is not in the journal")));
            }
            case Decision.ReplayRefusal replay -> {
                session.answers().confirm(entry.key());
                yield new PostResult.Refused(replay.reason());
            }
            case Decision.Conflict conflict ->
                throw new RequestRefusedException(Reason.IDEMPOTENCY_CONFLICT, "The key was used for another request");
            case Decision.Rejected rejected -> throw refusal(rejected);
            case Decision.Posted posted -> throw new IllegalStateException("Nothing is posted without accounts");
            case Decision.Refused refused -> throw new IllegalStateException("Nothing is refused without accounts");
        };
    }

    // Only a recording or a correction reads the net. An internal entry that touches the bank account is refused by
    // the decision before it needs one.
    private static BankNet lockBankNet(LedgerSession session, JournalEntry entry, List<Account> accounts) {
        boolean touchesBank = accounts.stream().anyMatch(account -> account.type() == AccountType.BANK_SAFEGUARDING);
        if (!touchesBank || entry.kind().classification() == EntryKind.Classification.INTERNAL) {
            return BankNet.NOT_LOADED;
        }
        var reference = entry.bankReference();
        long net = session.bankMovements().lockNet(reference);
        // Read after the lock. Every reversal of one entry carries that entry's bank reference, so a second one waits
        // here until the first has committed, and then sees it.
        boolean reversedBefore = entry.kind().isReversal()
                && session.journal().isReversed(entry.reversesEntryId().orElseThrow());
        return new BankNet.Loaded(reference, net, reversedBefore);
    }

    private PostResult write(LedgerSession session, Decision.Posted posted, Optional<String> traceparent) {
        var entry = RecordedEntry.of(posted.entry());
        var postingIds = entry.postings().stream()
                .map(posting -> ids.at(entry.createdAt()).toString())
                // Ascending in the order of the request, so that reading by id gives that order back. The text of a
                // UUID sorts as the database sorts it.
                .sorted()
                .map(java.util.UUID::fromString)
                .toList();
        var hash = RequestHash.of(posted.entry().entry());

        // One call, not one for each table: the accounts are locked until the commit that follows.
        session.entryWriter()
                .write(new EntryWrite(
                        posted.accounts(),
                        entry,
                        postingIds,
                        hash,
                        posted.bankMovement(),
                        posted.answer(),
                        posted.event(),
                        traceparent));
        return new PostResult.Accepted(entry);
    }

    private static RequestRefusedException refusal(Decision.Rejected rejected) {
        var reason = switch (rejected.rejection()) {
            case VALIDATION_FAILED -> Reason.VALIDATION_FAILED;
            case UNKNOWN_ACCOUNT -> Reason.UNKNOWN_ACCOUNT;
            case FORBIDDEN -> Reason.FORBIDDEN;
            case BANK_REFERENCE_ALREADY_RECORDED -> Reason.BANK_REFERENCE_ALREADY_RECORDED;
            case NET_CHANGED -> Reason.NET_CHANGED;
        };
        return new RequestRefusedException(reason, rejected.detail());
    }
}
