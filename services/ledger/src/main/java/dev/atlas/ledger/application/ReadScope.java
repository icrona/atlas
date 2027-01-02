package dev.atlas.ledger.application;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.MarketplaceId;
import java.util.function.Function;

/**
 * Which unit of work a query runs in: the marketplace's own for a caller of a marketplace, so that the database hides
 * every other row, and the platform's for a caller with platform scope (architecture, section 4.6).
 */
final class ReadScope {

    private ReadScope() {}

    static <T> T read(
            Caller caller,
            TenantUnitOfWork tenant,
            Function<Function<LedgerSession, T>, T> platform,
            Function<LedgerSession, T> work) {
        return caller.marketplaceId()
                .map(MarketplaceId::value)
                .map(marketplaceId -> tenant.execute(marketplaceId, work))
                .orElseGet(() -> platform.apply(work));
    }
}
