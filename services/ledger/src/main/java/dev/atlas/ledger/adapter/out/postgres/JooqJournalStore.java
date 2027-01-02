package dev.atlas.ledger.adapter.out.postgres;

import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.JOURNAL_ENTRIES;
import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.POSTINGS;
import static dev.atlas.ledger.adapter.out.postgres.jooq.ledger.Tables.REVERSED_ENTRIES;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.val;

import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.application.port.out.JournalStore;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.EntryKind;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.Money;
import dev.atlas.ledger.domain.Posting;
import dev.atlas.ledger.domain.RequestHash;
import dev.atlas.ledger.domain.Side;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.ResultQuery;
import org.jooq.Row7;
import org.jooq.impl.DSL;

final class JooqJournalStore implements JournalStore {

    private final DSLContext sql;

    JooqJournalStore(DSLContext sql) {
        this.sql = sql;
    }

    static ResultQuery<Record1<UUID>> insertEntry(
            DSLContext sql, RecordedEntry entry, RequestHash hash, Optional<String> traceparent) {
        return sql.insertInto(JOURNAL_ENTRIES)
                .set(JOURNAL_ENTRIES.ID, entry.id().value())
                .set(JOURNAL_ENTRIES.IDEMPOTENCY_KEY, entry.key().value())
                .set(JOURNAL_ENTRIES.REQUEST_HASH, hash.bytes())
                .set(
                        JOURNAL_ENTRIES.MARKETPLACE_ID,
                        entry.marketplaceId().map(MarketplaceId::value).orElse(null))
                .set(JOURNAL_ENTRIES.KIND, entry.kind().code())
                .set(JOURNAL_ENTRIES.REFERENCE, orNull(entry.reference()))
                .set(JOURNAL_ENTRIES.BANK_REFERENCE, orNull(entry.bankReference()))
                .set(
                        JOURNAL_ENTRIES.REVERSES_ENTRY_ID,
                        entry.reversesEntryId().map(EntryId::value).orElse(null))
                .set(JOURNAL_ENTRIES.ACTOR, orNull(entry.actor()))
                .set(JOURNAL_ENTRIES.REASON, orNull(entry.reason()))
                // The trace id is the second field of a traceparent.
                .set(
                        JOURNAL_ENTRIES.TRACE_ID,
                        traceparent.map(value -> value.split("-")[1]).orElse(null))
                .set(JOURNAL_ENTRIES.EFFECTIVE_AT, utc(entry.effectiveAt()))
                .set(JOURNAL_ENTRIES.CREATED_AT, utc(entry.createdAt()))
                .returningResult(JOURNAL_ENTRIES.ID);
    }

    /** All the postings of an entry in one insert. */
    static ResultQuery<Record1<UUID>> insertPostings(DSLContext sql, RecordedEntry entry, List<UUID> postingIds) {
        var marketplaceId = entry.marketplaceId().map(MarketplaceId::value).orElse(null);
        var rows = new ArrayList<Row7<UUID, UUID, UUID, UUID, String, Long, String>>();
        for (int line = 0; line < entry.postings().size(); line++) {
            var posting = entry.postings().get(line);
            rows.add(row(
                    val(entry.id().value(), POSTINGS.ENTRY_ID),
                    val(postingIds.get(line), POSTINGS.ID),
                    // Row-level security reads this column, and the database accepts a posting without it.
                    val(marketplaceId, POSTINGS.MARKETPLACE_ID),
                    val(posting.accountId().value(), POSTINGS.ACCOUNT_ID),
                    val(posting.side().name(), POSTINGS.SIDE),
                    val(posting.amount().amountMinor(), POSTINGS.AMOUNT_MINOR),
                    val(posting.amount().currency().getCurrencyCode(), POSTINGS.CURRENCY)));
        }
        return sql.insertInto(
                        POSTINGS,
                        POSTINGS.ENTRY_ID,
                        POSTINGS.ID,
                        POSTINGS.MARKETPLACE_ID,
                        POSTINGS.ACCOUNT_ID,
                        POSTINGS.SIDE,
                        POSTINGS.AMOUNT_MINOR,
                        POSTINGS.CURRENCY)
                .valuesOfRows(rows)
                .returningResult(POSTINGS.ID);
    }

    /** Its primary key is what refuses a second reversal, should the lock ever fail to. */
    static ResultQuery<Record1<UUID>> insertReversed(DSLContext sql, EntryId reversed) {
        return sql.insertInto(REVERSED_ENTRIES)
                .set(REVERSED_ENTRIES.ENTRY_ID, reversed.value())
                .returningResult(REVERSED_ENTRIES.ENTRY_ID);
    }

    // From its own table: the journal has no index on the pointer, and could only be searched month by month.
    @Override
    public boolean isReversed(EntryId id) {
        return sql.fetchExists(REVERSED_ENTRIES, REVERSED_ENTRIES.ENTRY_ID.eq(id.value()));
    }

    @Override
    public Optional<RecordedEntry> findById(EntryId id) {
        return findAll(List.of(id.value())).stream().findFirst();
    }

    @Override
    public List<RecordedEntry> findPage(Optional<AccountId> accountId, Optional<EntryId> after, int limit) {
        var ids = accountId
                // Through the index on (account_id, entry_id).
                .map(account -> sql.selectDistinct(POSTINGS.ENTRY_ID)
                        .from(POSTINGS)
                        .where(POSTINGS.ACCOUNT_ID.eq(account.value()))
                        .and(after.map(id -> POSTINGS.ENTRY_ID.gt(id.value())).orElseGet(DSL::noCondition))
                        .orderBy(POSTINGS.ENTRY_ID)
                        .limit(limit)
                        .fetch(POSTINGS.ENTRY_ID))
                .orElseGet(() -> sql.select(JOURNAL_ENTRIES.ID)
                        .from(JOURNAL_ENTRIES)
                        .where(after.map(id -> JOURNAL_ENTRIES.ID.gt(id.value()))
                                .orElseGet(DSL::noCondition))
                        .orderBy(JOURNAL_ENTRIES.ID)
                        .limit(limit)
                        .fetch(JOURNAL_ENTRIES.ID));
        return ids.isEmpty() ? List.of() : findAll(ids);
    }

    /** The entries of the ids that exist and are visible, in id order. */
    private List<RecordedEntry> findAll(List<UUID> ids) {
        var postings = new HashMap<UUID, List<Posting>>();
        sql.selectFrom(POSTINGS)
                .where(POSTINGS.ENTRY_ID.in(ids))
                // The ids of an entry's postings are ascending in the order the request gave them.
                .orderBy(POSTINGS.ENTRY_ID, POSTINGS.ID)
                .forEach(row -> postings.computeIfAbsent(row.getEntryId(), entry -> new ArrayList<>())
                        .add(new Posting(
                                new AccountId(row.getAccountId()),
                                Side.valueOf(row.getSide()),
                                Money.of(row.getAmountMinor(), row.getCurrency()))));
        return sql.selectFrom(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.ID.in(ids))
                .orderBy(JOURNAL_ENTRIES.ID)
                .fetch(row -> new RecordedEntry(
                        new EntryId(row.getId()),
                        new IdempotencyKey(row.getIdempotencyKey()),
                        Optional.ofNullable(row.getMarketplaceId()).map(MarketplaceId::new),
                        EntryKind.of(row.getKind()),
                        orEmpty(row.getReference()),
                        orEmpty(row.getBankReference()),
                        Optional.ofNullable(row.getReversesEntryId()).map(EntryId::new),
                        orEmpty(row.getActor()),
                        orEmpty(row.getReason()),
                        row.getEffectiveAt().toInstant(),
                        row.getCreatedAt().toInstant(),
                        postings.getOrDefault(row.getId(), List.of())));
    }

    private static String orNull(String text) {
        return text.isEmpty() ? null : text;
    }

    private static String orEmpty(String text) {
        return Objects.requireNonNullElse(text, "");
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
