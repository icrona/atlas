package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.BANK;
import static dev.atlas.ledger.domain.Fixtures.SELLER;
import static dev.atlas.ledger.domain.Fixtures.SHOP;
import static dev.atlas.ledger.domain.Fixtures.SUSPENSE;
import static dev.atlas.ledger.domain.Fixtures.credit;
import static dev.atlas.ledger.domain.Fixtures.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The vectors were computed outside this code, from the description of the canonical form. */
class RequestHashTest {

    private static final JournalEntry SMALL = new JournalEntry(
            new IdempotencyKey("unmatched:BANK-1"),
            Optional.empty(),
            EntryKind.UNMATCHED,
            "",
            "BANK-1",
            OptionalLong.empty(),
            Optional.empty(),
            "",
            "",
            Optional.empty(),
            List.of(debit(BANK, 100), credit(SUSPENSE, 100)));

    private static final Spec FULL = new Spec(
            "payin-reverse:BANK-1",
            Optional.of(SHOP),
            EntryKind.PAYIN_REVERSE,
            "order-7",
            "BANK-1",
            OptionalLong.of(-10000),
            Optional.of(EntryId.parse("22222222-2222-7222-8222-222222222222")),
            "ops@example",
            "caf\u00e9 \u2713",
            Optional.of(Instant.ofEpochSecond(1798761600, 123456789)),
            List.of(debit(SELLER, 10000), credit(BANK, 10000)));

    private record Spec(
            String key,
            Optional<MarketplaceId> marketplace,
            EntryKind kind,
            String reference,
            String bankReference,
            OptionalLong expected,
            Optional<EntryId> reverses,
            String actor,
            String reason,
            Optional<Instant> at,
            List<Posting> postings) {

        JournalEntry entry() {
            return new JournalEntry(
                    new IdempotencyKey(key),
                    marketplace,
                    kind,
                    reference,
                    bankReference,
                    expected,
                    reverses,
                    actor,
                    reason,
                    at,
                    postings);
        }
    }

    @Test
    void hasTheDocumentedByteForm() {
        assertThat(HexFormat.of().formatHex(RequestHash.canonicalForm(SMALL)))
                .isEqualTo(
                        "0000001761746c61732e6c65646765722e726571756573742e7631" // version
                                + "00000000" // no marketplace
                                + "00000009756e6d617463686564" // kind
                                + "00000000" // reference
                                + "0000000642414e4b2d31" // bank reference
                                + "00" // no expected net
                                + "00000000" // reverses nothing
                                + "00000000" // actor
                                + "00000000" // reason
                                + "00" // no effective time
                                + "00000002" // postings
                                + "0000000000007000800000000000000101000000000000006400000003534744"
                                + "0000000000007000800000000000000202000000000000006400000003534744");
    }

    @Test
    void matchesTheFixedVectors() {
        assertThat(RequestHash.of(SMALL))
                .hasToString("64eaced363f0b7a8616edf0bf1ffea7900b3602f37596dcb5697ed5e6e69bb47");
        assertThat(RequestHash.of(FULL.entry()))
                .hasToString("f3c3c85c947569f4e79dd03d5e80cbdb824e4de85d1ebf95d099e79136638556");
    }

    @Test
    void doesNotCoverTheKey() {
        var f = FULL;
        var other = new Spec(
                "payin-reverse:another",
                f.marketplace,
                f.kind,
                f.reference,
                f.bankReference,
                f.expected,
                f.reverses,
                f.actor,
                f.reason,
                f.at,
                f.postings);

        assertThat(RequestHash.of(other.entry())).isEqualTo(RequestHash.of(f.entry()));
    }

    @Test
    void coversEveryOtherField() {
        var f = FULL;
        var at = f.at.orElseThrow();
        var changed = Stream.of(
                new Spec(
                        f.key,
                        Optional.empty(),
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        "settle-reverse:1",
                        f.marketplace,
                        EntryKind.SETTLE_REVERSE,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        "order-8",
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        "BANK-2",
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        OptionalLong.of(10000),
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        Optional.of(EntryId.parse("44444444-4444-7444-8444-444444444444")),
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        "x",
                        f.reason,
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        "x",
                        f.at,
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        Optional.empty(),
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        Optional.of(at.plusSeconds(1)),
                        f.postings),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        Optional.of(at.plusNanos(1)),
                        f.postings),
                // the same postings in another order
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        f.postings.reversed()),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        List.of(debit(SUSPENSE, 10000), credit(BANK, 10000))),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        List.of(credit(SELLER, 10000), debit(BANK, 10000))),
                new Spec(
                        f.key,
                        f.marketplace,
                        f.kind,
                        f.reference,
                        f.bankReference,
                        f.expected,
                        f.reverses,
                        f.actor,
                        f.reason,
                        f.at,
                        List.of(debit(SELLER, 10001), credit(BANK, 10001))));

        var hashes = Stream.concat(Stream.of(f), changed)
                .map(spec -> RequestHash.of(spec.entry()))
                .toList();

        assertThat(hashes).hasSize(16).doesNotHaveDuplicates();
    }

    @Test
    void doesNotLetOneFieldRunIntoTheNext() {
        var left = new Spec(
                FULL.key,
                FULL.marketplace,
                FULL.kind,
                "ab",
                "c",
                FULL.expected,
                FULL.reverses,
                "",
                "",
                FULL.at,
                FULL.postings);
        var right = new Spec(
                FULL.key,
                FULL.marketplace,
                FULL.kind,
                "a",
                "bc",
                FULL.expected,
                FULL.reverses,
                "",
                "",
                FULL.at,
                FULL.postings);

        assertThat(RequestHash.of(left.entry())).isNotEqualTo(RequestHash.of(right.entry()));
    }

    @Test
    void goesToBytesAndBack() {
        var hash = RequestHash.of(SMALL);
        var bytes = hash.bytes();

        assertThat(bytes).hasSize(32);
        assertThat(RequestHash.fromBytes(bytes)).isEqualTo(hash).hasSameHashCodeAs(hash);
        assertThat(RequestHash.of(FULL.entry()).hashCode()).isNotEqualTo(hash.hashCode());
        assertThat(hash).isNotEqualTo(RequestHash.of(FULL.entry())).isNotEqualTo("text");

        var stored = RequestHash.fromBytes(bytes);
        bytes[0]++;
        stored.bytes()[0]++;
        assertThat(stored).isEqualTo(hash);
        assertThatThrownBy(() -> RequestHash.fromBytes(new byte[31])).isInstanceOf(IllegalArgumentException.class);
    }
}
