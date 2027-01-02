package dev.atlas.ledger.domain;

import java.util.Objects;

/** The first answer for a key, which is its answer for ever. */
public sealed interface StoredAnswer {

    RequestHash requestHash();

    record Accepted(RequestHash requestHash, EntryId entryId) implements StoredAnswer {
        public Accepted {
            Objects.requireNonNull(requestHash, "requestHash");
            Objects.requireNonNull(entryId, "entryId");
        }
    }

    record Refused(RequestHash requestHash, RefusalReason reason) implements StoredAnswer {
        public Refused {
            Objects.requireNonNull(requestHash, "requestHash");
            Objects.requireNonNull(reason, "reason");
        }
    }
}
