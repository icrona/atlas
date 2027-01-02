package dev.atlas.ledger.application.port.out;

import java.util.function.Function;

/**
 * Outbound port: one transaction that sees every marketplace. Only the use cases named in the architecture rules may
 * depend on it.
 */
public interface PlatformUnitOfWork {

    /** Commits when {@code work} returns, and rolls back when it throws. */
    <T> T execute(Function<LedgerSession, T> work);
}
