package dev.atlas.payments.application.port.out;

import java.util.OptionalInt;

/** Outbound port: the version of the schema in the ledger's database. */
public interface SchemaVersion {

    /** Empty when no migration has run. Throws when the database cannot be asked. */
    OptionalInt current();
}
