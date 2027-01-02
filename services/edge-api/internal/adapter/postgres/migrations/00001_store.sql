-- The tables of edge-api (system design, section 6, "edge"). console_roles and audit_log arrive with M3a-2.
-- There is no row-level security: every query filters by marketplace.

-- +goose Up
CREATE TABLE marketplaces (
    id                 uuid PRIMARY KEY,
    name               text        NOT NULL,
    state              text        NOT NULL CHECK (state IN ('PENDING', 'ACTIVE', 'SUSPENDED')),
    -- "platform" and the operator's subject.
    scope              text        NOT NULL,
    idempotency_key    text        NOT NULL,
    request_hash       bytea       NOT NULL,
    -- Kept so that a registration that stopped half way can be finished.
    requested_fee_rule jsonb       NOT NULL,
    -- The job that finishes a registration takes those older than a minute.
    created_at         timestamptz NOT NULL DEFAULT now(),
    confirmed_at       timestamptz,
    UNIQUE (scope, idempotency_key)
);

CREATE TABLE sellers (
    id              uuid PRIMARY KEY,
    marketplace_id  uuid        NOT NULL REFERENCES marketplaces (id),
    idempotency_key text        NOT NULL,
    request_hash    bytea       NOT NULL,
    display_name    text        NOT NULL CHECK (char_length(display_name) BETWEEN 1 AND 200),
    state           text        NOT NULL CHECK (state IN ('PENDING', 'ACTIVE')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    confirmed_at    timestamptz,
    UNIQUE (marketplace_id, idempotency_key)
);
CREATE INDEX sellers_by_marketplace ON sellers (marketplace_id, created_at DESC, id DESC);

CREATE TABLE api_keys (
    key_id           text PRIMARY KEY,
    marketplace_id   uuid        NOT NULL REFERENCES marketplaces (id),
    idempotency_key  text        NOT NULL,
    request_hash     bytea       NOT NULL,
    name             text        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
    -- Envelope encrypted with a KMS data key; the key id is the additional data. Never in clear.
    secret_encrypted bytea       NOT NULL,
    state            text        NOT NULL CHECK (state IN ('ACTIVE', 'REVOKED')),
    created_by       text        NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    last_used_at     timestamptz,
    revoked_at       timestamptz,
    confirmed_at     timestamptz,
    UNIQUE (marketplace_id, idempotency_key)
);

CREATE TABLE attention_items (
    id              uuid PRIMARY KEY,
    kind            text   NOT NULL,
    ref             text   NOT NULL,
    -- Empty for money that belongs to no marketplace yet.
    marketplace_id  uuid REFERENCES marketplaces (id),
    state           text   NOT NULL CHECK (state IN ('OPEN', 'CLOSED')),
    -- Empty for an item that a closing event stored and that was never open.
    opened_at       timestamptz,
    closed_at       timestamptz,
    closed_by       text CHECK (closed_by IN ('event', 'operator')),
    applied_version bigint NOT NULL,
    reason          text,
    trace_id        text,
    UNIQUE (kind, ref)
);

CREATE TABLE command_log (
    scope           text        NOT NULL,
    idempotency_key text        NOT NULL,
    request_hash    bytea       NOT NULL,
    result          jsonb       NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    confirmed_at    timestamptz,
    PRIMARY KEY (scope, idempotency_key)
);

CREATE TABLE inbox (
    message_id  uuid PRIMARY KEY,
    -- Inbox rows are kept 30 days, so a row needs its age.
    received_at timestamptz NOT NULL DEFAULT now()
);

GRANT SELECT, INSERT ON marketplaces, sellers, api_keys, attention_items, command_log TO edge_app;
-- Only what changes in the life of a row. Whose row it is never does: a key moved to another marketplace would sign
-- for that one.
GRANT UPDATE (state, confirmed_at) ON marketplaces, sellers TO edge_app;
GRANT UPDATE (state, last_used_at, revoked_at, confirmed_at) ON api_keys TO edge_app;
GRANT UPDATE (state, opened_at, closed_at, closed_by, applied_version, reason, trace_id) ON attention_items TO edge_app;
GRANT UPDATE (confirmed_at) ON command_log TO edge_app;
GRANT SELECT, INSERT ON inbox TO edge_app;
-- Readiness reads the schema version.
GRANT SELECT ON goose_db_version TO edge_app;

-- The checker reads everything except the encrypted secret.
GRANT SELECT ON marketplaces, sellers, attention_items, command_log, inbox TO edge_checker;
GRANT SELECT (key_id, marketplace_id, idempotency_key, request_hash, name, state, created_by, created_at,
    last_used_at, revoked_at, confirmed_at) ON api_keys TO edge_checker;
