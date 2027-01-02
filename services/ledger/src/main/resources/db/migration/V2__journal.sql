-- The journal, the stored answers, the bank movements and the outbox (system design, data model "ledger").
-- Privileges and row-level security are in V3.

-- A text column with a unique index is declared VARCHAR, which PostgreSQL treats as TEXT: jOOQ's code generator
-- reads these files with H2, and H2 cannot index TEXT.

-- OpenAccount is idempotent on its key. The three platform accounts of V1 have none.
ALTER TABLE ledger.accounts ADD COLUMN idempotency_key VARCHAR UNIQUE;

-- Partitioned by month on the id, see below.
CREATE TABLE ledger.journal_entries (
    id                UUID                     NOT NULL,
    idempotency_key   TEXT                     NOT NULL,
    request_hash      BYTEA                    NOT NULL,
    marketplace_id    UUID,
    kind              TEXT                     NOT NULL,
    reference         TEXT,
    bank_reference    TEXT,
    reverses_entry_id UUID,
    actor             TEXT,
    reason            TEXT,
    trace_id          TEXT,
    effective_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT journal_entries_pkey PRIMARY KEY (id),
    -- A tenant's pages of entries, in id order. The postings reference it too.
    CONSTRAINT journal_entries_marketplace_key UNIQUE (marketplace_id, id),
    CONSTRAINT journal_entries_reverses_fkey FOREIGN KEY (reverses_entry_id) REFERENCES ledger.journal_entries (id)
) /* [jooq ignore start] */ PARTITION BY RANGE (id) /* [jooq ignore stop] */;

-- marketplace_id repeats the entry's, so that the row-level security policy is one comparison on the row itself, with
-- no join to the entry. Whoever inserts a posting copies it from the entry. The second foreign key refuses any other
-- marketplace. It checks nothing when the posting's is null, so a posting of a marketplace's entry that leaves it out
-- is still accepted: the posting code must set it.
CREATE TABLE ledger.postings (
    entry_id       UUID    NOT NULL,
    id             UUID    NOT NULL,
    marketplace_id UUID,
    account_id     UUID    NOT NULL,
    side           TEXT    NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount_minor   BIGINT  NOT NULL CHECK (amount_minor > 0),
    currency       CHAR(3) NOT NULL,
    CONSTRAINT postings_pkey PRIMARY KEY (entry_id, id),
    CONSTRAINT postings_entry_fkey FOREIGN KEY (entry_id) REFERENCES ledger.journal_entries (id),
    CONSTRAINT postings_entry_marketplace_fkey FOREIGN KEY (marketplace_id, entry_id)
        REFERENCES ledger.journal_entries (marketplace_id, id),
    CONSTRAINT postings_account_fkey FOREIGN KEY (account_id) REFERENCES ledger.accounts (id)
) /* [jooq ignore start] */ PARTITION BY RANGE (entry_id) /* [jooq ignore stop] */;

-- The entries of one account, in id order, and the sum of its postings.
CREATE INDEX postings_account_idx ON ledger.postings (account_id, entry_id);

-- The first answer for a key: an entry, or a refusal. Not partitioned, so that a key is unique across all months.
CREATE TABLE ledger.entry_answers (
    idempotency_key VARCHAR                  NOT NULL PRIMARY KEY,
    request_hash    BYTEA                    NOT NULL,
    entry_id        UUID,
    refusal         TEXT,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    confirmed_at    TIMESTAMP WITH TIME ZONE,
    CONSTRAINT entry_answers_one_answer CHECK ((entry_id IS NULL) <> (refusal IS NULL))
);

-- The net on BANK_SAFEGUARDING of each bank reference.
CREATE TABLE ledger.bank_movements (
    bank_reference VARCHAR NOT NULL PRIMARY KEY,
    net_minor      BIGINT  NOT NULL DEFAULT 0
);

CREATE SEQUENCE ledger.outbox_seq;

CREATE TABLE ledger.outbox (
    event_id          UUID   NOT NULL PRIMARY KEY,
    seq               BIGINT NOT NULL DEFAULT nextval('ledger.outbox_seq') UNIQUE,
    aggregate_version BIGINT NOT NULL DEFAULT 1,
    payload           BYTEA  NOT NULL,
    trace_context     TEXT,
    published_at      TIMESTAMP WITH TIME ZONE,
    taken_at          TIMESTAMP WITH TIME ZONE
);

/* [jooq ignore start] */
ALTER SEQUENCE ledger.outbox_seq OWNED BY ledger.outbox.seq;

-- How a month is partitioned on a UUID.
-- A UUID version 7 starts with its time: 48 bits of Unix milliseconds, most significant byte first. PostgreSQL
-- compares UUIDs byte by byte, so ids sort by time and a plain range partition on the id column works. The bounds of a
-- month are the smallest UUID of its first millisecond (inclusive) and of the next month's first (exclusive), in UTC.
-- No extra column is needed, and a lookup by id reads one partition.
CREATE FUNCTION ledger.first_uuid_of(instant TIMESTAMP WITH TIME ZONE) RETURNS UUID
    LANGUAGE sql IMMUTABLE STRICT
    AS $$ SELECT (lpad(to_hex((extract(epoch FROM instant) * 1000)::bigint), 12, '0') || repeat('0', 20))::uuid $$;

-- Creates the partitions of one month of both journal tables, if they are not there. It runs as its owner, the
-- migrator, so that the service can create next month's partitions without any right to change the schema. The
-- argument is limited to the current month and the twelve after it.
-- The table is created first and attached second: CREATE TABLE ... PARTITION OF would lock out readers of the parent.
CREATE FUNCTION ledger.create_month_partitions(month DATE) RETURNS VOID
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp
    AS $$
DECLARE
    first_day  DATE := date_trunc('month', month::timestamp)::date;
    this_month DATE := date_trunc('month', now() AT TIME ZONE 'UTC')::date;
    parent     TEXT;
    child      TEXT;
BEGIN
    IF first_day IS NULL OR first_day < this_month OR first_day > this_month + interval '12 months' THEN
        RAISE EXCEPTION 'month % is not between the current month and twelve months ahead', month
            USING ERRCODE = 'invalid_parameter_value';
    END IF;
    -- Two callers at once: the second waits, then finds the tables.
    PERFORM pg_advisory_xact_lock(hashtextextended('ledger.create_month_partitions', 0));
    FOREACH parent IN ARRAY ARRAY ['journal_entries', 'postings'] LOOP
        child := parent || to_char(first_day, '"_y"YYYY"m"MM');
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
REVOKE ALL ON FUNCTION ledger.create_month_partitions(DATE) FROM PUBLIC;

-- The current month and the next two.
SELECT ledger.create_month_partitions((date_trunc('month', now() AT TIME ZONE 'UTC') + make_interval(months => n))::date)
FROM generate_series(0, 2) AS n;
/* [jooq ignore stop] */
