#!/bin/sh
# Creates edge-api's database and its three roles (architecture, section 4.6). A PostgreSQL superuser runs it once,
# before the first migration. It is written for /docker-entrypoint-initdb.d of the official PostgreSQL image.
#   edge_migrator  owns the database and the tables; only the migration step logs in with it
#   edge_app       the running service; it reads and writes, and deletes nothing
#   edge_checker   reads only
# The migrations grant the two their rights. edge has no row-level security: every query filters by marketplace.
set -eu

: "${EDGE_DB_MIGRATOR_PASSWORD:?is required}"
: "${EDGE_DB_PASSWORD:?is required}"
: "${EDGE_DB_CHECKER_PASSWORD:?is required}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "${POSTGRES_DB:-$POSTGRES_USER}" \
  -v migrator_password="$EDGE_DB_MIGRATOR_PASSWORD" \
  -v app_password="$EDGE_DB_PASSWORD" \
  -v checker_password="$EDGE_DB_CHECKER_PASSWORD" <<'SQL'
CREATE ROLE edge_migrator LOGIN PASSWORD :'migrator_password';
CREATE ROLE edge_app LOGIN PASSWORD :'app_password';
CREATE ROLE edge_checker LOGIN PASSWORD :'checker_password';

-- Timeouts from the architecture, section 7.5.
ALTER ROLE edge_migrator SET lock_timeout = '5s';
ALTER ROLE edge_app SET statement_timeout = '5s';
ALTER ROLE edge_checker SET default_transaction_read_only = on;
SELECT format('ALTER ROLE %I SET %s = %L', role, setting, value)
FROM unnest(ARRAY['edge_app', 'edge_checker']) AS role,
     (VALUES ('lock_timeout', '2s'),
             ('idle_in_transaction_session_timeout', '10s'),
             -- So that the server notices a client that vanished.
             ('tcp_keepalives_idle', '5s'),
             ('tcp_keepalives_interval', '2s'),
             ('tcp_keepalives_count', '3'),
             ('tcp_user_timeout', '10s')) AS s(setting, value)
\gexec

CREATE DATABASE edge OWNER edge_migrator;
-- PUBLIC may otherwise create temporary tables in any database it can connect to.
REVOKE ALL ON DATABASE edge FROM PUBLIC;
GRANT CONNECT ON DATABASE edge TO edge_app, edge_checker;
SQL
