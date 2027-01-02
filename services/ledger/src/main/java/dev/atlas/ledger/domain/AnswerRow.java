package dev.atlas.ledger.domain;

/** A new row of {@code entry_answers}. */
public record AnswerRow(IdempotencyKey key, StoredAnswer answer) {}
