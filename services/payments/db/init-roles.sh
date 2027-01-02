#!/bin/sh
# Creates the payments database and its four roles (architecture, section 4.6). A PostgreSQL superuser runs it once,
# before the first migration. It is written for /docker-entrypoint-initdb.d of the official PostgreSQL image.
#   payments_migrator  owns the database and the schema; only the migration step logs in with it
#   payments_tenant    the service, for work of one marketplace; row-level security shows it that marketplace only
#   payments_platform  the service, for work with no single marketplace; it sees every row
#   payments_checker   the invariant checker; reads only, and not the encrypted column
# The migrations grant the three their rights.
set -eu

: "${PAYMENTS_DB_MIGRATOR_PASSWORD:?is required}"
: "${PAYMENTS_DB_PASSWORD:?is required}"
: "${PAYMENTS_DB_TENANT_PASSWORD:?is required}"
: "${PAYMENTS_DB_CHECKER_PASSWORD:?is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "${POSTGRES_DB:-$POSTGRES_USER}" \
  -v migrator_password="$PAYMENTS_DB_MIGRATOR_PASSWORD" \
  -v platform_password="$PAYMENTS_DB_PASSWORD" \
  -v tenant_password="$PAYMENTS_DB_TENANT_PASSWORD" \
  -v checker_password="$PAYMENTS_DB_CHECKER_PASSWORD" <<'SQL'
CREATE ROLE payments_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE payments_platform LOGIN PASSWORD :'platform_password';
CREATE ROLE payments_tenant LOGIN PASSWORD :'tenant_password';
CREATE ROLE payments_checker LOGIN PASSWORD :'checker_password';

-- Timeouts from the architecture, section 7.5.
ALTER ROLE payments_migrator SET lock_timeout = '5s';
ALTER ROLE payments_platform SET statement_timeout = '5s';
ALTER ROLE payments_tenant SET statement_timeout = '5s';
-- The checker has no statement timeout: it reads every payment and is no request path.
ALTER ROLE payments_checker SET default_transaction_read_only = on;
SELECT format('ALTER ROLE %I SET %s = %L', role, setting, value)
FROM unnest(ARRAY['payments_platform', 'payments_tenant', 'payments_checker']) AS role,
     (VALUES ('lock_timeout', '2s'),
             ('idle_in_transaction_session_timeout', '10s'),
             -- So that the server notices a client that vanished: idle 5 s, then 3 probes 2 s apart; unacknowledged
             -- data 10 s.
             ('tcp_keepalives_idle', '5s'),
             ('tcp_keepalives_interval', '2s'),
             ('tcp_keepalives_count', '3'),
             ('tcp_user_timeout', '10s')) AS s(setting, value)
\gexec

CREATE DATABASE payments OWNER payments_migrator;
-- PUBLIC may otherwise create temporary tables in any database it can connect to.
REVOKE ALL ON DATABASE payments FROM PUBLIC;
GRANT CONNECT ON DATABASE payments TO payments_platform, payments_tenant, payments_checker;
SQL
