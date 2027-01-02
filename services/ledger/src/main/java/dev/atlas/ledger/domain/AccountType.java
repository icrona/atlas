package dev.atlas.ledger.domain;

/** The chart of accounts: normal side, limit, and who may own an account of the type. */
public enum AccountType {
    BANK_SAFEGUARDING(Side.DEBIT, true, true, false),
    SELLER_PENDING(Side.CREDIT, false, false, true),
    SELLER_AVAILABLE(Side.CREDIT, false, false, true),
    MARKETPLACE_FEES(Side.CREDIT, false, false, true),
    PAYOUTS_IN_TRANSIT(Side.CREDIT, false, false, true),
    REFUNDS_IN_TRANSIT(Side.CREDIT, false, true, true),
    SUSPENSE(Side.CREDIT, true, true, false);

    private final Side normalSide;
    private final boolean mayGoNegative;
    private final boolean platformOwned;
    private final boolean marketplaceOwned;

    AccountType(Side normalSide, boolean mayGoNegative, boolean platformOwned, boolean marketplaceOwned) {
        this.normalSide = normalSide;
        this.mayGoNegative = mayGoNegative;
        this.platformOwned = platformOwned;
        this.marketplaceOwned = marketplaceOwned;
    }

    /** A posting on this side raises the balance. The other side lowers it. */
    public Side normalSide() {
        return normalSide;
    }

    public boolean mayGoNegative() {
        return mayGoNegative;
    }

    public boolean mayBeOwnedByThePlatform() {
        return platformOwned;
    }

    public boolean mayBeOwnedByAMarketplace() {
        return marketplaceOwned;
    }
}
