-- The tables of payments in milestone 3a-1 (system design, "Data model"). The others arrive with milestones 3b and 4.

CREATE TABLE payments.marketplace_accounts (
    marketplace_id                UUID NOT NULL PRIMARY KEY,
    fees_account_id               UUID NOT NULL,
    payouts_in_transit_account_id UUID NOT NULL,
    refunds_in_transit_account_id UUID NOT NULL,
    confirmed_at                  TIMESTAMP WITH TIME ZONE
);

CREATE TABLE payments.fee_rules (
    marketplace_id UUID    NOT NULL PRIMARY KEY,
    rate_bps       INTEGER NOT NULL CHECK (rate_bps BETWEEN 0 AND 10000),
    fixed_minor    BIGINT  NOT NULL CHECK (fixed_minor >= 0)
);

CREATE TABLE payments.seller_wallets (
    seller_id            UUID NOT NULL PRIMARY KEY,
    marketplace_id       UUID NOT NULL,
    pending_account_id   UUID NOT NULL,
    available_account_id UUID NOT NULL,
    confirmed_at         TIMESTAMP WITH TIME ZONE
);

CREATE TABLE payments.payments (
    id                 UUID    NOT NULL PRIMARY KEY,
    marketplace_id     UUID    NOT NULL,
    seller_id          UUID    NOT NULL,
    order_reference    TEXT    NOT NULL,
    scope              TEXT    NOT NULL,
    idempotency_key    TEXT    NOT NULL,
    request_hash       BYTEA   NOT NULL,
    amount_minor       BIGINT  NOT NULL CHECK (amount_minor > 0),
    -- A fee above the amount is never stored (I6).
    fee_minor          BIGINT  NOT NULL CHECK (fee_minor >= 0 AND fee_minor <= amount_minor),
    currency           CHAR(3) NOT NULL,
    virtual_account    TEXT    NOT NULL,
    state              TEXT    NOT NULL
        CHECK (state IN ('AWAITING_PAYMENT', 'HELD', 'RELEASED', 'REFUNDING', 'REFUNDED', 'EXPIRED')),
    release_attempt    INTEGER NOT NULL DEFAULT 1 CHECK (release_attempt >= 1),
    aggregate_version  BIGINT  NOT NULL DEFAULT 1,
    claim              TEXT,
    claim_request      BYTEA,
    claim_hash_version INTEGER,
    claim_context      JSONB,
    claimed_at         TIMESTAMP WITH TIME ZONE,
    next_attempt_at    TIMESTAMP WITH TIME ZONE,
    expires_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    confirmed_at       TIMESTAMP WITH TIME ZONE
);

CREATE TABLE payments.bank_credits (
    bank_reference           TEXT    NOT NULL,
    -- Null until matched.
    marketplace_id           UUID,
    payment_id               UUID REFERENCES payments.payments (id),
    virtual_account          TEXT    NOT NULL,
    amount_minor             BIGINT  NOT NULL CHECK (amount_minor > 0),
    value_at                 TIMESTAMP WITH TIME ZONE NOT NULL,
    sender_account_encrypted BYTEA   NOT NULL,
    sender_last_four         TEXT    NOT NULL,
    state                    TEXT    NOT NULL
        CHECK (state IN ('RECEIVED', 'MATCHED', 'UNMATCHED', 'ASSIGNED_TO_SELLER', 'RETURNING',
                         'RETURNED_TO_SENDER', 'REVERSED', 'OFFSET')),
    unmatched_seq            INTEGER NOT NULL DEFAULT 0,
    written_off_at           TIMESTAMP WITH TIME ZONE,
    contradicted_at          TIMESTAMP WITH TIME ZONE,
    aggregate_version        BIGINT  NOT NULL DEFAULT 1,
    claim                    TEXT,
    claim_request            BYTEA,
    claim_hash_version       INTEGER,
    claim_context            JSONB,
    claimed_at               TIMESTAMP WITH TIME ZONE,
    next_attempt_at          TIMESTAMP WITH TIME ZONE,
    confirmed_at             TIMESTAMP WITH TIME ZONE
);

CREATE TABLE payments.command_log (
    scope           TEXT  NOT NULL,
    idempotency_key TEXT  NOT NULL,
    request_hash    BYTEA NOT NULL,
    result          JSONB NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    confirmed_at    TIMESTAMP WITH TIME ZONE
);

CREATE TABLE payments.state_changes (
    id             UUID NOT NULL PRIMARY KEY,
    -- A UUID, or a bank reference.
    aggregate_id   TEXT NOT NULL,
    aggregate_type TEXT NOT NULL,
    -- Null for a credit that no marketplace has yet.
    marketplace_id UUID,
    -- Null for the change that creates the aggregate.
    from_state     TEXT,
    to_state       TEXT NOT NULL,
    at             TIMESTAMP WITH TIME ZONE NOT NULL,
    cause          TEXT NOT NULL,
    trace_id       TEXT
);

CREATE SEQUENCE payments.outbox_seq;

CREATE TABLE payments.outbox (
    event_id          UUID   NOT NULL PRIMARY KEY,
    seq               BIGINT NOT NULL DEFAULT nextval('payments.outbox_seq') UNIQUE,
    event_type        TEXT   NOT NULL,
    event_key         TEXT   NOT NULL,
    aggregate_version BIGINT NOT NULL,
    payload           BYTEA  NOT NULL,
    trace_context     TEXT,
    published_at      TIMESTAMP WITH TIME ZONE,
    taken_at          TIMESTAMP WITH TIME ZONE
);

/* [jooq ignore start] */
-- Keys on text columns are added here: the code generator's parser cannot index TEXT.
ALTER TABLE payments.payments ADD UNIQUE (virtual_account), ADD UNIQUE (scope, idempotency_key);
ALTER TABLE payments.bank_credits ADD PRIMARY KEY (bank_reference);
ALTER TABLE payments.command_log ADD PRIMARY KEY (scope, idempotency_key);

ALTER SEQUENCE payments.outbox_seq OWNED BY payments.outbox.seq;

-- The relay finds rows by what is unpublished. Partial, so that it holds only the rows that still wait.
CREATE INDEX outbox_unpublished_idx ON payments.outbox (seq) WHERE published_at IS NULL;
/* [jooq ignore stop] */
