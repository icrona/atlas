package dev.atlas.payments.application.port.out;

import java.util.function.Function;

/** Outbound port: one transaction that sees every marketplace. Only named use cases may have it. */
public interface PlatformUnitOfWork {

    <T> T execute(Function<PaymentsSession, T> work);
}
