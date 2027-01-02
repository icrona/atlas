package dev.atlas.payments.application.port.out;

import dev.atlas.payments.domain.SellerId;
import dev.atlas.payments.domain.SellerWallet;

/** Outbound port: sellers' wallets. */
public interface SellerWalletStore {

    /** Whether the wallet is stored. When it is, writes so, so that the commit waits for a standby. */
    boolean confirm(SellerId sellerId);

    /**
     * Stores the wallet. A stored one stays as it is. False when the seller's id has a wallet that this transaction may
     * not see.
     */
    boolean save(SellerWallet wallet);
}
