package dev.atlas.payments.adapter.out.postgres;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.table;

import dev.atlas.payments.application.port.out.SchemaVersion;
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
                .mapToInt(JooqSchemaVersion::major)
                .max();
    }

    // Migrations are V1, V2 and so on. A later V2_1 is stored as "2.1" and counts as 2.
    static int major(String version) {
        var dot = version.indexOf('.');
        return Integer.parseInt(dot < 0 ? version : version.substring(0, dot));
    }
}
