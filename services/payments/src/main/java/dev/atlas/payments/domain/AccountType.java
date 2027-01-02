package dev.atlas.payments.domain;

/** The types of account payments asks the ledger to open, by their names in the chart of accounts. */
public enum AccountType {
    MARKETPLACE_FEES,
    PAYOUTS_IN_TRANSIT,
    REFUNDS_IN_TRANSIT,
    SELLER_PENDING,
    SELLER_AVAILABLE
}
