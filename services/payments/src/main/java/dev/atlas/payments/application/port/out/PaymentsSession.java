package dev.atlas.payments.application.port.out;

/** The stores, inside one transaction. */
public interface PaymentsSession {

    MarketplaceStore marketplaces();

    SellerWalletStore sellerWallets();

    OutboxStore outbox();
}
