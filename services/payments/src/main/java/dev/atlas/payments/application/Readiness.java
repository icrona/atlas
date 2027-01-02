package dev.atlas.payments.application;

import dev.atlas.payments.application.port.out.SchemaVersion;
import java.lang.System.Logger.Level;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Says whether this instance can serve. It can when it has started, is not stopping, reaches its database, and the
 * schema is at least as new as it needs. A newer schema is fine, so that old instances stay ready after a migration.
 * When the database or the schema makes it not ready, it logs why: once, until it has been ready again.
 */
public final class Readiness {

    private static final System.Logger log = System.getLogger(Readiness.class.getName());

    private final SchemaVersion schemaVersion;
    private final int lowestSchemaVersion;
    private volatile boolean started;
    private volatile boolean stopping;
    private final AtomicBoolean failing = new AtomicBoolean();

    public Readiness(SchemaVersion schemaVersion, int lowestSchemaVersion) {
        this.schemaVersion = schemaVersion;
        this.lowestSchemaVersion = lowestSchemaVersion;
    }

    public void started() {
        started = true;
    }

    public void stopping() {
        stopping = true;
    }

    public boolean isReady() {
        if (!started || stopping) {
            return false;
        }
        try {
            var current = schemaVersion.current();
            if (current.isEmpty()) {
                return notReady("no migration has run", null);
            }
            if (current.getAsInt() < lowestSchemaVersion) {
                return notReady(
                        "the schema version is " + current.getAsInt() + ", this build needs " + lowestSchemaVersion,
                        null);
            }
            failing.set(false);
            return true;
        } catch (RuntimeException e) {
            return notReady("the schema version cannot be read", e);
        }
    }

    // Probes come every few seconds, so only the first of a run of failures is logged.
    private boolean notReady(String reason, RuntimeException cause) {
        if (failing.compareAndSet(false, true)) {
            log.log(Level.WARNING, "Not ready: " + reason, cause);
        }
        return false;
    }
}
