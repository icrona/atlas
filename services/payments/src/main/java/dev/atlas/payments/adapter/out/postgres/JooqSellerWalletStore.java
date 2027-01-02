package dev.atlas.payments.adapter.out.postgres;

import static dev.atlas.payments.adapter.out.postgres.jooq.payments.Tables.SELLER_WALLETS;
import static org.jooq.impl.DSL.field;

import dev.atlas.payments.application.port.out.SellerWalletStore;
import dev.atlas.payments.domain.SellerId;
import dev.atlas.payments.domain.SellerWallet;
import java.time.OffsetDateTime;
import org.jooq.DSLContext;

final class JooqSellerWalletStore implements SellerWalletStore {

    private final DSLContext sql;

    JooqSellerWalletStore(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public boolean confirm(SellerId sellerId) {
        return sql.update(SELLER_WALLETS)
                        .set(SELLER_WALLETS.CONFIRMED_AT, field("clock_timestamp()", OffsetDateTime.class))
                        .where(SELLER_WALLETS.SELLER_ID.eq(sellerId.value()))
                        .execute()
                == 1;
    }

    @Override
    public boolean save(SellerWallet wallet) {
        sql.insertInto(SELLER_WALLETS)
                .set(SELLER_WALLETS.SELLER_ID, wallet.sellerId().value())
                .set(SELLER_WALLETS.MARKETPLACE_ID, wallet.marketplaceId().value())
                .set(SELLER_WALLETS.PENDING_ACCOUNT_ID, wallet.pending().value())
                .set(SELLER_WALLETS.AVAILABLE_ACCOUNT_ID, wallet.available().value())
                .onConflictDoNothing()
                .execute();
        // Row-level security shows only the caller's own row, so another marketplace's is not confirmed.
        return confirm(wallet.sellerId());
    }
}
