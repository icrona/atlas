-- A wallet is read by its owner, on every read of a seller's balances.
/* [jooq ignore start] */
CREATE INDEX accounts_owner_ref ON ledger.accounts (owner_ref, id);
/* [jooq ignore stop] */
