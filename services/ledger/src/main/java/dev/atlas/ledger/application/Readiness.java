package dev.atlas.ledger.application;

/**
 * Says whether this instance can serve. It can when it has started, is not stopping, reaches its database, and the
 * schema is at least as new as it needs. A newer schema is fine, so that old instances stay ready after a migration.
 */
public final class Readiness {

    private final SchemaVersion schemaVersion;
    private final int lowestSchemaVersion;
    private volatile boolean started;
    private volatile boolean stopping;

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
            return current.isPresent() && current.getAsInt() >= lowestSchemaVersion;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
