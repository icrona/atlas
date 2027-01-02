package dev.atlas.payments.adapter.out.postgres;

import dev.atlas.payments.application.PaymentsOverloadedException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Lets as many transactions through as the pool has connections, and makes the others wait, but not for long. The pool
 * has the same timeout of its own, but it reports a busy pool and an unreachable database with the same error. With
 * the gate in front, a wait at the gate means busy, and a failure of the pool means the database.
 */
final class ConnectionGate {

    private final Semaphore connections;
    private final Duration wait;

    ConnectionGate(int connections, Duration wait) {
        // Fair, so that no call is passed over until its time is up.
        this.connections = new Semaphore(connections, true);
        this.wait = wait;
    }

    <T> T through(Supplier<T> transaction) {
        try {
            if (!connections.tryAcquire(wait.toNanos(), TimeUnit.NANOSECONDS)) {
                throw new PaymentsOverloadedException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentsOverloadedException();
        }
        try {
            return transaction.get();
        } finally {
            connections.release();
        }
    }
}
