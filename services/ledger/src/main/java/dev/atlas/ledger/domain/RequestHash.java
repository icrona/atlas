package dev.atlas.ledger.domain;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

/**
 * SHA-256 over every field of a journal entry except its key.
 *
 * <p>The canonical form, version 1. All numbers are big-endian. TEXT is a 4-byte length in bytes, then UTF-8, with no
 * normalisation; absent is length 0. A UUID in TEXT is its 36-character lower-case form. OPTIONAL is the byte 0, or the
 * byte 1 and the value.
 *
 * <ol>
 *   <li>TEXT {@code atlas.ledger.request.v1}
 *   <li>TEXT marketplace id
 *   <li>TEXT kind, for example {@code payin}
 *   <li>TEXT reference
 *   <li>TEXT bank reference
 *   <li>OPTIONAL expected net: 8 bytes, signed
 *   <li>TEXT reversed entry id
 *   <li>TEXT actor
 *   <li>TEXT reason
 *   <li>OPTIONAL effective time: 8 bytes of seconds since 1970 (signed), 4 bytes of nanoseconds
 *   <li>4 bytes: number of postings; then for each, in the order given: the account id as 16 bytes, 1 byte for the side
 *       (1 debit, 2 credit), 8 bytes of minor units, TEXT currency code
 * </ol>
 *
 * A stored hash is compared with a new one for ever, so this form must never change. A change is a new version.
 */
public final class RequestHash {

    private static final String VERSION = "atlas.ledger.request.v1";
    private static final int LENGTH = 32;

    private final byte[] digest;

    private RequestHash(byte[] digest) {
        this.digest = digest;
    }

    public static RequestHash of(JournalEntry entry) {
        try {
            return new RequestHash(MessageDigest.getInstance("SHA-256").digest(canonicalForm(entry)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK has SHA-256", e);
        }
    }

    /** From the stored bytes. */
    public static RequestHash fromBytes(byte[] digest) {
        if (digest.length != LENGTH) {
            throw new IllegalArgumentException("A request hash is 32 bytes");
        }
        return new RequestHash(digest.clone());
    }

    public byte[] bytes() {
        return digest.clone();
    }

    static byte[] canonicalForm(JournalEntry entry) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            text(out, VERSION);
            text(out, entry.marketplaceId().map(MarketplaceId::toString).orElse(""));
            text(out, entry.kind().code());
            text(out, entry.reference());
            text(out, entry.bankReference());
            out.writeBoolean(entry.expectedNetMinor().isPresent());
            if (entry.expectedNetMinor().isPresent()) {
                out.writeLong(entry.expectedNetMinor().getAsLong());
            }
            text(out, entry.reversesEntryId().map(EntryId::toString).orElse(""));
            text(out, entry.actor());
            text(out, entry.reason());
            out.writeBoolean(entry.effectiveAt().isPresent());
            if (entry.effectiveAt().isPresent()) {
                out.writeLong(entry.effectiveAt().get().getEpochSecond());
                out.writeInt(entry.effectiveAt().get().getNano());
            }
            out.writeInt(entry.postings().size());
            for (var posting : entry.postings()) {
                uuid(out, posting.accountId().value());
                out.writeByte(
                        switch (posting.side()) {
                            case DEBIT -> 1;
                            case CREDIT -> 2;
                        });
                out.writeLong(posting.amount().amountMinor());
                text(out, posting.amount().currency().getCurrencyCode());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static void text(DataOutputStream out, String value) throws IOException {
        var utf8 = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        out.write(utf8);
    }

    private static void uuid(DataOutputStream out, UUID value) throws IOException {
        out.writeLong(value.getMostSignificantBits());
        out.writeLong(value.getLeastSignificantBits());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof RequestHash hash && Arrays.equals(digest, hash.digest);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(digest);
    }

    @Override
    public String toString() {
        return HexFormat.of().formatHex(digest);
    }
}
