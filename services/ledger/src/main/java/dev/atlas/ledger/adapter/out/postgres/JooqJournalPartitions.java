package dev.atlas.ledger.adapter.out.postgres;

import dev.atlas.ledger.application.port.out.JournalPartitions;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Locale;
import org.jooq.DSLContext;

/**
 * The partitions as migration V2 names them. They are made by {@code ledger.create_month_partitions}, which runs as the
 * migrator, so the service needs no right to change the schema.
 */
final class JooqJournalPartitions implements JournalPartitions {

    // Making a month stops posting while it waits for its locks and while it works. It gives up after this long and
    // runs again later, so that posting never gives way to it. Well under the 250 ms that a call waits for a
    // connection, and under the second after which the server looks for a deadlock.
    private static final String LOCK_WAIT = "100ms";

    private final DSLContext sql;

    JooqJournalPartitions(DSLContext sql) {
        this.sql = sql;
    }

    @Override
    public YearMonth currentMonth() {
        // now(), as the function that makes the partitions uses to say which months it accepts.
        return YearMonth.from(sql.fetchSingle("SELECT date_trunc('month', now() AT TIME ZONE 'UTC')::date")
                .get(0, LocalDate.class));
    }

    @Override
    public boolean exists(YearMonth month) {
        var suffix = String.format(Locale.ROOT, "_y%04dm%02d", month.getYear(), month.getMonthValue());
        return sql.fetchSingle(
                        "SELECT to_regclass(?) IS NOT NULL AND to_regclass(?) IS NOT NULL",
                        "ledger.journal_entries" + suffix,
                        "ledger.postings" + suffix)
                .get(0, Boolean.class);
    }

    @Override
    public void create(YearMonth month) {
        sql.execute("SET LOCAL lock_timeout = '" + LOCK_WAIT + "'");
        sql.fetch(
                "SELECT ledger.create_month_partitions(CAST(? AS date))",
                month.atDay(1).toString());
    }
}
