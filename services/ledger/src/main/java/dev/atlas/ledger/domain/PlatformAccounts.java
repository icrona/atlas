package dev.atlas.ledger.domain;

/** The platform's accounts that have a name in code. The first migration gives them these ids. */
public final class PlatformAccounts {

    public static final AccountId BANK_SAFEGUARDING = AccountId.parse("00000000-0000-7000-8000-000000000001");
    public static final AccountId SUSPENSE = AccountId.parse("00000000-0000-7000-8000-000000000002");

    private PlatformAccounts() {}
}
