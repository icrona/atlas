-- The accounts of the ledger and the three platform accounts. The journal tables arrive in milestone 2.
CREATE TABLE ledger.accounts (
    id             UUID    NOT NULL PRIMARY KEY,
    marketplace_id UUID,
    type           TEXT    NOT NULL,
    owner_ref      TEXT,
    currency       CHAR(3) NOT NULL,
    normal_side    TEXT    NOT NULL CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    allow_negative BOOLEAN NOT NULL,
    balance_minor  BIGINT  NOT NULL DEFAULT 0,
    version        BIGINT  NOT NULL DEFAULT 0,
    CONSTRAINT accounts_balance_limit CHECK (allow_negative OR balance_minor >= 0)
);

INSERT INTO ledger.accounts (id, type, currency, normal_side, allow_negative)
VALUES ('00000000-0000-7000-8000-000000000001', 'BANK_SAFEGUARDING', 'SGD', 'DEBIT', TRUE),
       ('00000000-0000-7000-8000-000000000002', 'SUSPENSE', 'SGD', 'CREDIT', TRUE),
       ('00000000-0000-7000-8000-000000000003', 'REFUNDS_IN_TRANSIT', 'SGD', 'CREDIT', FALSE);

/* [jooq ignore start] */
-- The runtime role reads. It gets write rights with the first command, and never rights on the schema itself.
GRANT USAGE ON SCHEMA ledger TO ledger_platform;
GRANT SELECT ON ledger.accounts TO ledger_platform;
GRANT SELECT ON ledger.flyway_schema_history TO ledger_platform;
/* [jooq ignore stop] */
