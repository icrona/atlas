package dev.atlas.payments.adapter.out.postgres;

import static dev.atlas.payments.adapter.out.postgres.jooq.payments.Tables.FEE_RULES;
import static dev.atlas.payments.adapter.out.postgres.jooq.payments.Tables.MARKETPLACE_ACCOUNTS;
import static org.jooq.impl.DSL.field;

import dev.atlas.payments.application.port.out.MarketplaceStore;
import dev.atlas.payments.domain.FeeRule;
import dev.atlas.payments.domain.MarketplaceAccounts;
import dev.atlas.payments.domain.MarketplaceId;
import java.time.OffsetDateTime;
import org.jooq.DSLContext;

final class JooqMarketplaceStore implements MarketplaceStore {

    private final DSLContext sql;

    JooqMarketplaceStore(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public boolean confirm(MarketplaceId marketplaceId) {
        return sql.update(MARKETPLACE_ACCOUNTS)
                        .set(MARKETPLACE_ACCOUNTS.CONFIRMED_AT, field("clock_timestamp()", OffsetDateTime.class))
                        .where(MARKETPLACE_ACCOUNTS.MARKETPLACE_ID.eq(marketplaceId.value()))
                        .execute()
                == 1;
    }

    @Override
    public boolean registered(MarketplaceId marketplaceId) {
        return sql.fetchExists(MARKETPLACE_ACCOUNTS, MARKETPLACE_ACCOUNTS.MARKETPLACE_ID.eq(marketplaceId.value()));
    }

    // Both rows in one transaction, so a marketplace has its accounts exactly when it has its fee rule. Two calls at
    // once get the same accounts from the ledger, and the first fee rule stays.
    @Override
    public void save(MarketplaceAccounts accounts, FeeRule feeRule) {
        sql.insertInto(MARKETPLACE_ACCOUNTS)
                .set(
                        MARKETPLACE_ACCOUNTS.MARKETPLACE_ID,
                        accounts.marketplaceId().value())
                .set(MARKETPLACE_ACCOUNTS.FEES_ACCOUNT_ID, accounts.fees().value())
                .set(
                        MARKETPLACE_ACCOUNTS.PAYOUTS_IN_TRANSIT_ACCOUNT_ID,
                        accounts.payoutsInTransit().value())
                .set(
                        MARKETPLACE_ACCOUNTS.REFUNDS_IN_TRANSIT_ACCOUNT_ID,
                        accounts.refundsInTransit().value())
                .onConflictDoNothing()
                .execute();
        sql.insertInto(FEE_RULES)
                .set(FEE_RULES.MARKETPLACE_ID, accounts.marketplaceId().value())
                .set(FEE_RULES.RATE_BPS, feeRule.rateBps())
                .set(FEE_RULES.FIXED_MINOR, feeRule.fixedMinor())
                .onConflictDoNothing()
                .execute();
        // The other call's rows may be the ones that stayed: this answer then speaks for them.
        confirm(accounts.marketplaceId());
    }
}
