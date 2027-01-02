package dev.atlas.ledger.domain;

import java.util.List;
import java.util.Optional;

/** What to do with one request to post. Only {@code Refused} and {@code Posted} write anything new. */
public sealed interface Decision {

    /** The key already has this entry. Write {@code confirmed_at} and commit before answering. */
    record Replay(EntryId entryId) implements Decision {}

    /** The key already has a refusal. Write {@code confirmed_at} and commit before answering. */
    record ReplayRefusal(RefusalReason reason) implements Decision {}

    /** The key has an answer for another request: {@code IDEMPOTENCY_CONFLICT}. */
    record Conflict() implements Decision {}

    /** Write nothing and roll back. The key stays free. */
    record Rejected(Rejection rejection, String detail) implements Decision {}

    /** Store the answer and commit. No balance and no bank movement may change. */
    record Refused(AnswerRow answer) implements Decision {
        public RefusalReason reason() {
            return ((StoredAnswer.Refused) answer.answer()).reason();
        }
    }

    /**
     * Write everything in one transaction. The accounts are the ones the entry touches, with their new balances, in lock
     * order. The bank movement is present when the entry touches {@code BANK_SAFEGUARDING}.
     */
    record Posted(
            PostedEntry entry,
            List<Account> accounts,
            Optional<BankMovement> bankMovement,
            AnswerRow answer,
            EntryPosted event)
            implements Decision {
        public Posted {
            accounts = List.copyOf(accounts);
        }
    }

    enum Rejection {
        VALIDATION_FAILED,
        UNKNOWN_ACCOUNT,
        FORBIDDEN,
        BANK_REFERENCE_ALREADY_RECORDED,
        NET_CHANGED
    }
}
