package dev.atlas.payments.application.port.out;

import dev.atlas.payments.domain.MarketplaceId;
import java.util.function.Function;

/** Outbound port: one transaction that sees the rows of one marketplace only. */
public interface TenantUnitOfWork {

    <T> T execute(MarketplaceId marketplaceId, Function<PaymentsSession, T> work);
}
