package dev.atlas.ledger.adapter.contract;

import com.google.protobuf.Timestamp;
import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.Money;
import dev.atlas.contracts.ledger.v1.Posting;
import dev.atlas.contracts.ledger.v1.Side;
import dev.atlas.ledger.application.RecordedEntry;
import java.time.Instant;

/** An entry as the contracts write it. Both the gRPC answers and the outbox event carry it. */
public final class EntryMessages {

    private EntryMessages() {}

    public static Entry entry(RecordedEntry entry) {
        var message = Entry.newBuilder()
                .setId(entry.id().toString())
                .setIdempotencyKey(entry.key().value())
                .setMarketplaceId(entry.marketplaceId().map(Object::toString).orElse(""))
                .setKind(entry.kind().code())
                .setReference(entry.reference())
                .setBankReference(entry.bankReference())
                .setReversesEntryId(
                        entry.reversesEntryId().map(Object::toString).orElse(""))
                .setActor(entry.actor())
                .setReason(entry.reason())
                .setEffectiveAt(time(entry.effectiveAt()))
                .setCreatedAt(time(entry.createdAt()));
        for (var posting : entry.postings()) {
            message.addPostings(Posting.newBuilder()
                    .setAccountId(posting.accountId().toString())
                    .setSide(
                            switch (posting.side()) {
                                case DEBIT -> Side.SIDE_DEBIT;
                                case CREDIT -> Side.SIDE_CREDIT;
                            })
                    .setAmount(Money.newBuilder()
                            .setAmountMinor(posting.amount().amountMinor())
                            .setCurrency(posting.amount().currency().getCurrencyCode())));
        }
        return message.build();
    }

    public static Timestamp time(Instant instant) {
        return Timestamp.newBuilder()
                .setSeconds(instant.getEpochSecond())
                .setNanos(instant.getNano())
                .build();
    }
}
