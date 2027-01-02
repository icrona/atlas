package dev.atlas.ledger.adapter.in.grpc;

import com.google.protobuf.Timestamp;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.EntryKind;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.InvalidEntryException;
import dev.atlas.ledger.domain.JournalEntry;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.Money;
import dev.atlas.ledger.domain.Posting;
import dev.atlas.ledger.domain.Side;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/** A request to post, as a journal entry. Every failure here is an {@link IllegalArgumentException}. */
final class PostRequests {

    // The range of google.protobuf.Timestamp: the years 0001 to 9999.
    private static final long FIRST_SECOND = -62_135_596_800L;
    private static final long LAST_SECOND = 253_402_300_799L;

    private PostRequests() {}

    static JournalEntry toEntry(PostEntryRequest request) {
        return new JournalEntry(
                new IdempotencyKey(request.getIdempotencyKey()),
                optional(request.getMarketplaceId()).map(MarketplaceId::parse),
                EntryKind.of(request.getKind()),
                request.getReference(),
                request.getBankReference(),
                request.hasExpectedNetMinor() ? OptionalLong.of(request.getExpectedNetMinor()) : OptionalLong.empty(),
                optional(request.getReversesEntryId()).map(EntryId::parse),
                request.getActor(),
                request.getReason(),
                request.hasEffectiveAt() ? Optional.of(instant(request.getEffectiveAt())) : Optional.empty(),
                request.getPostingsList().stream().map(PostRequests::posting).toList());
    }

    private static Posting posting(dev.atlas.contracts.ledger.v1.Posting posting) {
        var side = switch (posting.getSide()) {
            case SIDE_DEBIT -> Side.DEBIT;
            case SIDE_CREDIT -> Side.CREDIT;
            case SIDE_UNSPECIFIED, UNRECOGNIZED -> throw new InvalidEntryException("A posting is a debit or a credit");
        };
        return new Posting(
                AccountId.parse(posting.getAccountId()),
                side,
                Money.of(
                        posting.getAmount().getAmountMinor(),
                        posting.getAmount().getCurrency()));
    }

    private static Instant instant(Timestamp time) {
        if (time.getSeconds() < FIRST_SECOND
                || time.getSeconds() > LAST_SECOND
                || time.getNanos() < 0
                || time.getNanos() > 999_999_999) {
            throw new InvalidEntryException("The effective time is out of range");
        }
        return Instant.ofEpochSecond(time.getSeconds(), time.getNanos());
    }

    private static Optional<String> optional(String text) {
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }
}
