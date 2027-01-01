package dev.atlas.ledger.adapter.out.persistence;

import org.flywaydb.core.Flyway;

/** Applies the plain SQL migrations. Only the one-shot migration step uses it, with the migrator role. */
public final class SchemaMigrator {

    static final String SCHEMA = "ledger";

    private SchemaMigrator() {}

    public static void migrate(String url, String user, String password) {
        Flyway.configure()
                .dataSource(url, user, password)
                .defaultSchema(SCHEMA)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }
}
