package dev.atlas.ledger.domain;

/** The new net of a bank reference: the signed amount its entries have moved on {@code BANK_SAFEGUARDING}. */
public record BankMovement(String bankReference, long netMinor) {}
