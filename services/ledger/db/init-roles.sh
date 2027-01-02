#!/bin/sh
# Creates the ledger's database and its four roles (architecture, section 4.6). A PostgreSQL superuser runs it once,
# before the first migration. It is written for /docker-entrypoint-initdb.d of the official PostgreSQL image.
#   ledger_migrator  owns the database and the schema; only the migration step logs in with it
#   ledger_tenant    the service, for work of one marketplace; row-level security shows it that marketplace only
#   ledger_platform  the service, for work with no single marketplace; it sees every row
#   ledger_checker   the invariant checker; reads only
# The migrations grant the three their rights.
set -eu

: "${LEDGER_DB_MIGRATOR_PASSWORD:?is required}"
: "${LEDGER_DB_PASSWORD:?is required}"
: "${LEDGER_DB_TENANT_PASSWORD:?is required}"
: "${LEDGER_DB_CHECKER_PASSWORD:?is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "${POSTGRES_DB:-$POSTGRES_USER}" \
  -v migrator_password="$LEDGER_DB_MIGRATOR_PASSWORD" \
  -v platform_password="$LEDGER_DB_PASSWORD" \
  -v tenant_password="$LEDGER_DB_TENANT_PASSWORD" \
  -v checker_password="$LEDGER_DB_CHECKER_PASSWORD" <<'SQL'
CREATE ROLE ledger_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE ledger_platform LOGIN PASSWORD :'platform_password';
CREATE ROLE ledger_tenant LOGIN PASSWORD :'tenant_password';
CREATE ROLE ledger_checker LOGIN PASSWORD :'checker_password';

-- Timeouts from the architecture, section 7.5.
ALTER ROLE ledger_migrator SET lock_timeout = '5s';
ALTER ROLE ledger_platform SET statement_timeout = '5s';
ALTER ROLE ledger_tenant SET statement_timeout = '5s';
-- The checker has no statement timeout: it reads the whole journal and is no request path.
ALTER ROLE ledger_checker SET default_transaction_read_only = on;
SELECT format('ALTER ROLE %I SET %s = %L', role, setting, value)
FROM unnest(ARRAY['ledger_platform', 'ledger_tenant', 'ledger_checker']) AS role,
     (VALUES ('lock_timeout', '2s'),
             ('idle_in_transaction_session_timeout', '10s'),
             -- So that the server notices a client that vanished: idle 5 s, then 3 probes 2 s apart; unacknowledged
             -- data 10 s.
             ('tcp_keepalives_idle', '5s'),
             ('tcp_keepalives_interval', '2s'),
             ('tcp_keepalives_count', '3'),
             ('tcp_user_timeout', '10s')) AS s(setting, value)
\gexec

CREATE DATABASE ledger OWNER ledger_migrator;
-- PUBLIC may otherwise create temporary tables in any database it can connect to.
REVOKE ALL ON DATABASE ledger FROM PUBLIC;
GRANT CONNECT ON DATABASE ledger TO ledger_platform, ledger_tenant, ledger_checker;
SQL
