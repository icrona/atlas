package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.Account;

/** An account as a listing returns it: with its owner, and the reference it was opened with, which may be empty. */
public record ListedAccount(Account account, String ownerRef) {}
