package dev.atlas.ledger.application.port.out;

import java.util.UUID;
import java.util.function.Function;

/** Outbound port: one transaction that sees the rows of one marketplace only (architecture, section 4.6). */
public interface TenantUnitOfWork {

    /** Commits when {@code work} returns, and rolls back when it throws. */
    <T> T execute(UUID marketplaceId, Function<LedgerSession, T> work);
}
