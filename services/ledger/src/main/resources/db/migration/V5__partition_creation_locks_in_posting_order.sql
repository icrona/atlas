-- Making a month while entries are posted (V2) deadlocked with posting. Attaching a partition copies the parent's
-- foreign keys to it, and that takes SHARE ROW EXCLUSIVE, which stops writers, on accounts, journal_entries, postings
-- and the journal's partitions. V2 came to journal_entries first and to accounts later. A posting writes accounts first
-- and the journal later, so each could hold what the other waited for.
--
-- The function now takes the three table locks itself, before anything else and in posting's order. A posting that
-- has not yet written accounts waits for the function. One that has written accounts finishes first. Readers are not
-- stopped: nothing here takes ACCESS EXCLUSIVE on a table that is in use. How long the function waits for a lock is for
-- the caller to set, with lock_timeout.

/* [jooq ignore start] */
CREATE OR REPLACE FUNCTION ledger.create_month_partitions(month DATE) RETURNS VOID
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
    AS $$
DECLARE
    first_day  DATE := date_trunc('month', month::timestamp)::date;
    this_month DATE := date_trunc('month', now() AT TIME ZONE 'UTC')::date;
    suffix     TEXT;
    parent     TEXT;
    child      TEXT;
BEGIN
    IF first_day IS NULL OR first_day < this_month OR first_day > this_month + interval '12 months' THEN
        RAISE EXCEPTION 'month % is not between the current month and twelve months ahead', month
            USING ERRCODE = 'invalid_parameter_value';
    END IF;
    -- Two callers at once: the second waits, then finds the tables.
    PERFORM pg_advisory_xact_lock(hashtextextended('ledger.create_month_partitions', 0));
    suffix := to_char(first_day, '"_y"YYYY"m"MM');
    -- A call for a month that is there stops no writer.
    IF to_regclass('ledger.journal_entries' || suffix) IS NOT NULL
            AND to_regclass('ledger.postings' || suffix) IS NOT NULL THEN
        RETURN;
    END IF;
    -- The order is the fix: do not change it. ONLY, because a writer comes to a partition through its parent.
    LOCK TABLE ONLY ledger.accounts, ONLY ledger.journal_entries, ONLY ledger.postings IN SHARE ROW EXCLUSIVE MODE;
    FOREACH parent IN ARRAY ARRAY ['journal_entries', 'postings'] LOOP
        child := parent || suffix;
        IF to_regclass('ledger.' || child) IS NULL THEN
            EXECUTE format('CREATE TABLE ledger.%I (LIKE ledger.%I INCLUDING DEFAULTS INCLUDING CONSTRAINTS)',
                           child, parent);
            EXECUTE format('ALTER TABLE ledger.%I ATTACH PARTITION ledger.%I FOR VALUES FROM (%L) TO (%L)',
                           parent, child,
                           ledger.first_uuid_of(first_day::timestamp AT TIME ZONE 'UTC'),
                           ledger.first_uuid_of((first_day + interval '1 month') AT TIME ZONE 'UTC'));
        END IF;
    END LOOP;
END
$$;
/* [jooq ignore stop] */
