package dev.atlas.ledger.adapter.out.persistence;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.table;

import dev.atlas.ledger.application.SchemaVersion;
import java.util.OptionalInt;
import org.jooq.DSLContext;

/** Reads Flyway's history table. Flyway creates it, so jOOQ has no generated class for it. */
public final class JooqSchemaVersion implements SchemaVersion {

    private final DSLContext sql;

    public JooqSchemaVersion(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public OptionalInt current() {
        var version = field(name("version"), String.class);
        return sql
                .select(version)
                .from(table(name(SchemaMigrator.SCHEMA, "flyway_schema_history")))
                .where(field(name("success"), Boolean.class).isTrue())
                .and(version.isNotNull())
                .queryTimeout(2)
                .fetch(version)
                .stream()
                // Versions are whole numbers: V1, V2 and so on.
                .mapToInt(Integer::parseInt)
                .max();
    }
}
