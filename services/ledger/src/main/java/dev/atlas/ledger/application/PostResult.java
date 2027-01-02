package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.RefusalReason;

/** The ledger's answer for a key, new or repeated: an entry, or a stored refusal. */
public sealed interface PostResult {

    record Accepted(RecordedEntry entry) implements PostResult {}

    record Refused(RefusalReason reason) implements PostResult {}
}
