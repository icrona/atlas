-- The queries of edge-api. sqlc writes their Go code into internal/gen/db, which is not committed.
-- Every query filters by marketplace. FindKey is the one exception: it is how the marketplace is found.

-- name: FindKey :one
SELECT k.key_id, k.marketplace_id, k.state, k.secret_encrypted, k.last_used_at, m.state AS marketplace_state
FROM api_keys k
JOIN marketplaces m ON m.id = k.marketplace_id
WHERE k.key_id = $1;

-- At most once a minute, so that a busy key does not write its row on every request, from any instance.
-- name: TouchKey :exec
UPDATE api_keys SET last_used_at = now()
WHERE marketplace_id = $1 AND key_id = $2 AND (last_used_at IS NULL OR last_used_at < now() - interval '1 minute');

-- name: LockMarketplace :one
SELECT state FROM marketplaces WHERE id = $1 FOR UPDATE;

-- name: KeyByIdempotencyKey :one
SELECT key_id, marketplace_id, name, state, created_by, created_at, request_hash
FROM api_keys
WHERE marketplace_id = $1 AND idempotency_key = $2;

-- name: CountActiveKeys :one
SELECT count(*) FROM api_keys WHERE marketplace_id = $1 AND state = 'ACTIVE';

-- name: InsertKey :one
INSERT INTO api_keys (key_id, marketplace_id, idempotency_key, request_hash, name, secret_encrypted, state, created_by)
VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
RETURNING created_at;

-- name: ConfirmKey :exec
UPDATE api_keys SET confirmed_at = now() WHERE marketplace_id = $1 AND key_id = $2 AND confirmed_at IS NULL;
