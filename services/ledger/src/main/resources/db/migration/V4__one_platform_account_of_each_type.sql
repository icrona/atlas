-- A platform account has no marketplace. There is one of each type in a currency, made by a migration: the ledger
-- refuses to open another, and this index refuses it in the database too.
/* [jooq ignore start] */
CREATE UNIQUE INDEX accounts_platform_type_currency ON ledger.accounts (type, currency) WHERE marketplace_id IS NULL;
/* [jooq ignore stop] */
