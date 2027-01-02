package dev.atlas.ledger.domain;

import dev.atlas.ledger.domain.Decision.Rejected;
import dev.atlas.ledger.domain.Decision.Rejection;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * How an entry is posted (system design, section 3), with no database. The adapter begins a transaction, locks the key,
 * loads the stored answer, calls {@link #answerWithoutPosting}; if that is empty, it locks the accounts of {@link
 * JournalEntry#accountsInLockOrder()}, then the bank movement row for a recording or a correction, and calls {@link
 * #decide}.
 */
public final class PostingDecision {

    private PostingDecision() {}

    /**
     * Steps 1 and 2: what needs no account. Empty means: go on and lock. A stored answer wins over every later rule, and
     * the net is not checked again.
     */
    public static Optional<Decision> answerWithoutPosting(
            Caller caller, JournalEntry entry, Optional<StoredAnswer> stored) {
        // Before the stored answer: a caller that may not post learns nothing about a key.
        if (!caller.service().equals(Caller.PAYMENTS)) {
            return Optional.of(forbidden("Only payments posts entries"));
        }
        if (caller.marketplaceId().isPresent()
                && entry.marketplaceId().isPresent()
                && !caller.marketplaceId().equals(entry.marketplaceId())) {
            return Optional.of(forbidden("The entry names another marketplace than the token"));
        }
        return stored.map(answer -> {
            if (!answer.requestHash().equals(RequestHash.of(entry))) {
                return new Decision.Conflict();
            }
            return switch (answer) {
                case StoredAnswer.Accepted accepted -> new Decision.Replay(accepted.entryId());
                case StoredAnswer.Refused refused -> new Decision.ReplayRefusal(refused.reason());
            };
        });
    }

    /**
     * The whole decision.
     *
     * @param lockedAccounts the accounts of the entry that exist, in ascending id order
     * @param bankNet the net of the entry's bank reference before this request, zero when there was no row; {@link
     *     BankNet#NOT_LOADED} only for an entry that does not touch {@code BANK_SAFEGUARDING}
     * @param stored the answer stored for the key
     * @throws IllegalStateException if the entry touches {@code BANK_SAFEGUARDING} and the net was not loaded, or was
     *     loaded for another reference: a fault in the caller, not a refusal
     */
    public static Decision decide(
            Caller caller,
            JournalEntry entry,
            List<Account> lockedAccounts,
            BankNet bankNet,
            Optional<StoredAnswer> stored,
            Stamp stamp) {
        var early = answerWithoutPosting(caller, entry, stored);
        if (early.isPresent()) {
            return early.get();
        }
        var accounts = byId(lockedAccounts);
        var refusedBy = checkAccounts(caller, entry, accounts);
        if (refusedBy.isPresent()) {
            return refusedBy.get();
        }

        var bankDelta = BigInteger.ZERO;
        boolean touchesBank = false;
        for (var posting : entry.postings()) {
            if (accounts.get(posting.accountId()).type() == AccountType.BANK_SAFEGUARDING) {
                var amount = BigInteger.valueOf(posting.amount().amountMinor());
                touchesBank = true;
                bankDelta = bankDelta.add(posting.side() == Side.DEBIT ? amount : amount.negate());
            }
        }

        var classification = entry.kind().classification();
        if (touchesBank == (classification == EntryKind.Classification.INTERNAL)) {
            return invalid("A recording or a correction, and nothing else, touches BANK_SAFEGUARDING");
        }

        Optional<BankMovement> movement = Optional.empty();
        if (touchesBank) {
            var loaded = loaded(entry, bankNet);
            long before = loaded.netMinor();
            if (bankDelta.signum() == 0) {
                return invalid("The entry moves nothing on BANK_SAFEGUARDING");
            }
            if (entry.kind().isReversal()
                    && !bankDelta.equals(
                            BigInteger.valueOf(entry.expectedNetMinor().orElseThrow())
                                    .negate())) {
                return invalid("A reversal moves the expected net back, no more and no less");
            }
            // The net rule comes before the limits, so a refusal for lack of money is never stored for an entry that
            // the net would refuse.
            if (classification == EntryKind.Classification.RECORDING && before != 0) {
                return new Rejected(
                        Rejection.BANK_REFERENCE_ALREADY_RECORDED, "The bank reference already has a movement");
            }
            if (classification == EntryKind.Classification.CORRECTION
                    && before != entry.expectedNetMinor().orElseThrow()) {
                return new Rejected(Rejection.NET_CHANGED, "The stored net is not the expected net");
            }
            // The net alone does not stop this: a restore records the reference again, and the net matches once more.
            // After the net rule, so a second reversal with nothing recorded since is still told that the net changed.
            if (entry.kind().isReversal() && loaded.reversedBefore()) {
                return invalid("The entry was already reversed");
            }
            var net = bankDelta.add(BigInteger.valueOf(before));
            if (!fitsInLong(net)) {
                return invalid("The net of the bank reference is out of range");
            }
            movement = Optional.of(new BankMovement(entry.bankReference(), net.longValue()));
        }

        var after = new ArrayList<Account>();
        boolean outOfRange = false;
        for (var id : entry.accountsInLockOrder()) {
            var own = entry.postings().stream()
                    .filter(posting -> posting.accountId().equals(id))
                    .toList();
            var changed = accounts.get(id).apply(own);
            if (changed.isEmpty()) {
                outOfRange = true;
            } else if (changed.get().breaksLimit()) {
                var refusal = new StoredAnswer.Refused(RequestHash.of(entry), RefusalReason.INSUFFICIENT_FUNDS);
                return new Decision.Refused(new AnswerRow(entry.key(), refusal));
            } else {
                after.add(changed.get());
            }
        }
        if (outOfRange) {
            return invalid("A balance would be out of range");
        }

        var posted = new PostedEntry(stamp.entryId(), entry, stamp.now());
        return new Decision.Posted(
                posted,
                after,
                movement,
                new AnswerRow(entry.key(), new StoredAnswer.Accepted(RequestHash.of(entry), stamp.entryId())),
                new EntryPosted(stamp.eventId(), posted, 1, stamp.now()));
    }

    private static BankNet.Loaded loaded(JournalEntry entry, BankNet bankNet) {
        if (bankNet instanceof BankNet.Loaded loaded && loaded.bankReference().equals(entry.bankReference())) {
            return loaded;
        }
        throw new IllegalStateException("The net of the entry's bank reference was not loaded");
    }

    private static Map<AccountId, Account> byId(List<Account> lockedAccounts) {
        var accounts = new HashMap<AccountId, Account>();
        AccountId previous = null;
        for (var account : lockedAccounts) {
            if (previous != null && previous.compareTo(account.id()) >= 0) {
                throw new IllegalArgumentException("Accounts are locked in ascending id order, each once");
            }
            previous = account.id();
            accounts.put(previous, account);
        }
        return accounts;
    }

    private static Optional<Decision> checkAccounts(
            Caller caller, JournalEntry entry, Map<AccountId, Account> accounts) {
        var ids = entry.accountsInLockOrder();
        if (!accounts.keySet().containsAll(ids)) {
            return Optional.of(new Rejected(Rejection.UNKNOWN_ACCOUNT, "An account is unknown"));
        }
        var allowed = entry.marketplaceId().or(caller::marketplaceId);
        MarketplaceId seen = null;
        for (var id : ids) {
            switch (accounts.get(id).owner()) {
                case Owner.Platform platform -> {}
                case Owner.Unknown unknown -> {
                    return Optional.of(forbidden("The owner of an account is not known"));
                }
                case Owner.Marketplace owner -> {
                    if (allowed.isPresent() && !allowed.get().equals(owner.id())) {
                        return Optional.of(forbidden("An account belongs to another marketplace"));
                    }
                    if (seen != null && !seen.equals(owner.id())) {
                        return Optional.of(invalid("An entry cannot span two marketplaces"));
                    }
                    seen = owner.id();
                }
            }
        }
        if (seen != null && entry.marketplaceId().isEmpty()) {
            return Optional.of(invalid("The entry must name the marketplace of its accounts"));
        }
        var currency = entry.postings().getFirst().amount().currency();
        if (ids.stream().anyMatch(id -> !accounts.get(id).balance().currency().equals(currency))) {
            return Optional.of(invalid("A posting is not in the currency of its account"));
        }
        return Optional.empty();
    }

    private static boolean fitsInLong(BigInteger value) {
        return value.bitLength() < Long.SIZE;
    }

    private static Rejected invalid(String detail) {
        return new Rejected(Rejection.VALIDATION_FAILED, detail);
    }

    private static Rejected forbidden(String detail) {
        return new Rejected(Rejection.FORBIDDEN, detail);
    }
}
