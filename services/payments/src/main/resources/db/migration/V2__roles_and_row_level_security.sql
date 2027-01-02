-- What each runtime role may do (architecture, section 4.6). The roles are made by db/init-roles.sh. No runtime role
-- may delete a row: removing old rows arrives with milestone 5.

/* [jooq ignore start] */
GRANT USAGE ON SCHEMA payments TO payments_platform, payments_tenant, payments_checker;
GRANT SELECT ON payments.flyway_schema_history TO payments_platform;

-- Tenant: creates, reads and releases payments, and registers a seller, for one marketplace. It has no right on
-- bank_credits, and on the outbox it may only insert: an event has no marketplace column to filter on.
GRANT SELECT, INSERT ON payments.payments, payments.seller_wallets, payments.state_changes, payments.command_log
    TO payments_tenant;
GRANT UPDATE (state, release_attempt, aggregate_version, claim, claim_request, claim_hash_version, claim_context,
    claimed_at, next_attempt_at, confirmed_at) ON payments.payments TO payments_tenant;
GRANT UPDATE (confirmed_at) ON payments.seller_wallets, payments.command_log TO payments_tenant;
GRANT SELECT ON payments.fee_rules, payments.marketplace_accounts TO payments_tenant;
GRANT INSERT ON payments.outbox TO payments_tenant;
GRANT USAGE ON SEQUENCE payments.outbox_seq TO payments_tenant;

-- Platform: registration, ingestion, assignment, the schedulers and the relay. It does not create payments or
-- wallets: a marketplace does.
GRANT SELECT ON payments.payments, payments.seller_wallets TO payments_platform;
GRANT UPDATE (state, release_attempt, aggregate_version, claim, claim_request, claim_hash_version, claim_context,
    claimed_at, next_attempt_at, confirmed_at) ON payments.payments TO payments_platform;
GRANT SELECT, INSERT ON payments.marketplace_accounts, payments.fee_rules, payments.bank_credits,
    payments.command_log, payments.state_changes, payments.outbox TO payments_platform;
GRANT UPDATE (confirmed_at) ON payments.marketplace_accounts, payments.command_log TO payments_platform;
GRANT UPDATE (marketplace_id, payment_id, state, unmatched_seq, contradicted_at, aggregate_version, claim,
    claim_request, claim_hash_version, claim_context, claimed_at, next_attempt_at, confirmed_at)
    ON payments.bank_credits TO payments_platform;
GRANT UPDATE (taken_at, published_at) ON payments.outbox TO payments_platform;
GRANT USAGE ON SEQUENCE payments.outbox_seq TO payments_platform;

-- Checker: reads everything but the encrypted column, and writes nothing.
GRANT SELECT ON payments.payments, payments.marketplace_accounts, payments.fee_rules, payments.seller_wallets,
    payments.command_log, payments.state_changes, payments.outbox TO payments_checker;
GRANT SELECT (bank_reference, marketplace_id, payment_id, virtual_account, amount_minor, value_at,
    sender_last_four, state, unmatched_seq, written_off_at, contradicted_at, aggregate_version, claim, claim_request,
    claim_hash_version, claim_context, claimed_at, next_attempt_at, confirmed_at)
    ON payments.bank_credits TO payments_checker;

-- Row-level security on every table with a marketplace_id, and on command_log. FORCE applies the policies to the
-- owner too. There is deliberately no policy for the migrator, so it sees no row of these tables: a later migration
-- that must change rows says so, with ALTER TABLE ... NO FORCE ROW LEVEL SECURITY before and FORCE after, in its own
-- transaction.
--
-- The tenant's marketplace is the setting atlas.marketplace_id, set for one transaction. A session that has used it
-- once reads '' afterwards, not null, hence nullif. With no marketplace the comparison is null, and no row passes.
-- A row without a marketplace (an unmatched credit) matches no setting, so a tenant never sees one.
DO $$
DECLARE
    name TEXT;
BEGIN
    FOREACH name IN ARRAY ARRAY['payments', 'bank_credits', 'command_log', 'fee_rules', 'marketplace_accounts',
                                'seller_wallets', 'state_changes']
    LOOP
        EXECUTE format('ALTER TABLE payments.%I ENABLE ROW LEVEL SECURITY', name);
        EXECUTE format('ALTER TABLE payments.%I FORCE ROW LEVEL SECURITY', name);
        EXECUTE format('CREATE POLICY platform_all ON payments.%I TO payments_platform USING (true) WITH CHECK (true)',
                       name);
        EXECUTE format('CREATE POLICY checker_reads ON payments.%I FOR SELECT TO payments_checker USING (true)', name);
    END LOOP;

    FOREACH name IN ARRAY ARRAY['payments', 'fee_rules', 'marketplace_accounts', 'seller_wallets', 'state_changes']
    LOOP
        EXECUTE format('CREATE POLICY tenant_own ON payments.%I TO payments_tenant'
                       || ' USING (marketplace_id = nullif(current_setting(''atlas.marketplace_id'', true), '''')::uuid)',
                       name);
    END LOOP;
END
$$;

-- A marketplace's commands have its id as their scope.
CREATE POLICY tenant_own ON payments.command_log TO payments_tenant
    USING (scope = nullif(current_setting('atlas.marketplace_id', true), ''));
/* [jooq ignore stop] */
