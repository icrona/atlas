#!/bin/sh
# Creates the ledger's database and its two roles. A PostgreSQL superuser runs it once, before the first migration.
# It is written for /docker-entrypoint-initdb.d of the official PostgreSQL image.
#   ledger_migrator  owns the database and the schema; only the migration step logs in with it
#   ledger_platform  the role the service runs as; the migrations grant it its rights
set -eu

: "${LEDGER_DB_MIGRATOR_PASSWORD:?is required}"
: "${LEDGER_DB_PASSWORD:?is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "${POSTGRES_DB:-$POSTGRES_USER}" \
  -v migrator_password="$LEDGER_DB_MIGRATOR_PASSWORD" \
  -v platform_password="$LEDGER_DB_PASSWORD" <<'SQL'
CREATE ROLE ledger_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE ledger_platform LOGIN PASSWORD :'platform_password';

-- Timeouts from the architecture, section 7.5.
ALTER ROLE ledger_migrator SET lock_timeout = '5s';
ALTER ROLE ledger_platform SET lock_timeout = '2s';
ALTER ROLE ledger_platform SET statement_timeout = '5s';
ALTER ROLE ledger_platform SET idle_in_transaction_session_timeout = '10s';
-- So that the server notices a client that vanished: idle 5 s, then 3 probes 2 s apart; unacknowledged data 10 s.
ALTER ROLE ledger_platform SET tcp_keepalives_idle = '5s';
ALTER ROLE ledger_platform SET tcp_keepalives_interval = '2s';
ALTER ROLE ledger_platform SET tcp_keepalives_count = 3;
ALTER ROLE ledger_platform SET tcp_user_timeout = '10s';

CREATE DATABASE ledger OWNER ledger_migrator;
-- PUBLIC may otherwise create temporary tables in any database it can connect to.
REVOKE ALL ON DATABASE ledger FROM PUBLIC;
GRANT CONNECT ON DATABASE ledger TO ledger_platform;
SQL
