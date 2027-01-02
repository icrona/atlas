#!/usr/bin/env bash
# "make smoke": checks acceptance tests 2, 3, 4 and 6 of milestone 1 against the running stack. It stops the ledger
# and PostgreSQL on the way, and starts them again, also when a check fails.
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile core "$@"; }

account=00000000-0000-7000-8000-000000000001
unknown=00000000-0000-7000-8000-00000000ffff

work=$(mktemp -d)
stopped=false

restore() {
  code=$?
  if [[ $stopped == true ]]; then
    echo "Making sure that every container is healthy again."
    # Never recreate: a new container would lose the telemetry setting that tools/up.sh gave it.
    if ! compose up --detach --no-build --no-recreate --wait --wait-timeout 180; then
      echo "The stack could not be restored. See 'make ps' and 'make logs'." >&2
      code=1
    fi
  fi
  rm -rf "$work"
  exit "$code"
}
trap restore EXIT

fail() {
  echo "FAIL: $1" >&2
  if [[ -s $work/body ]]; then
    echo "Last body: $(cat "$work/body")" >&2
  fi
  exit 1
}

# get <url> sets $status and $seconds, and leaves the body in $work/body and the headers in $work/headers. A request
# with no answer has status 000.
get() {
  local out
  : >"$work/body"
  : >"$work/headers"
  out=$(curl --silent --noproxy '*' --max-time 10 --output "$work/body" --dump-header "$work/headers" \
    --write-out '%{http_code} %{time_total}' "$1") || true
  status=${out% *}
  seconds=${out#* }
}

expect() {
  get "$1"
  [[ $status == "$2" ]] || fail "$3: expected $2, got $status"
}

# await <url> <status> <limit in seconds>
await() {
  local deadline=$((SECONDS + $3))
  until get "$1" && [[ $status == "$2" ]]; do
    ((SECONDS < deadline)) || fail "$1 did not answer $2 within $3 seconds; last answer $status"
    sleep 1
  done
}

# trace_header sets $trace_id to the X-Trace-Id of the last answer, and fails unless it is 32 hex digits.
trace_header() {
  trace_id=$(tr -d '\r' <"$work/headers" | awk -F': *' 'tolower($1) == "x-trace-id" { print $2 }')
  [[ $trace_id =~ ^[0-9a-f]{32}$ ]] || fail "X-Trace-Id is '$trace_id', not 32 hex digits"
}

# check_json <python expression about "body">
check_json() {
  python3 -I -c 'import json, sys
body = json.load(open(sys.argv[1]))
sys.exit(0 if eval(sys.argv[2]) else 1)' "$work/body" "$1" || fail "unexpected body"
}

# Asked once, while every container runs: a stopped container has no port to ask for.
address() {
  local hostport
  hostport=$(compose port "$1" "$2") && [[ -n $hostport ]] || fail "$1 is not running. Run 'make up' first."
  echo "http://$hostport"
}
api=$(address edge-api 8080)
edge_ops=$(address edge-api 8082)
ledger_ops=$(address ledger 8081)
route=$api/dev/v1/accounts

expect "$edge_ops/readyz" 200 "edge-api is not ready. Run 'make up' first"
expect "$ledger_ops/readyz" 200 "ledger is not ready. Run 'make up' first"

echo "Test 2: the balance of the bank safeguarding account"
expect "$route/$account/balance" 200 "balance"
check_json "body == {'account_id': '$account', 'type': 'BANK_SAFEGUARDING',
  'balance': {'amount': 0, 'currency': 'SGD'}}"
trace_header
echo "PASS: 200, the expected body and X-Trace-Id $trace_id"

echo "Test 3: unknown and malformed ids"
expect "$route/$unknown/balance" 404 "unknown id"
trace_header
check_json "body['code'] == 'NOT_FOUND' and body['trace_id'] == '$trace_id'"
echo "PASS: unknown id answers 404 NOT_FOUND, and its trace_id equals X-Trace-Id"
expect "$route/not-a-uuid/balance" 400 "malformed id"
check_json "body['code'] == 'VALIDATION_FAILED'"
echo "PASS: malformed id answers 400 VALIDATION_FAILED"

echo "Test 4: the ledger is stopped"
stopped=true
compose stop ledger
for _ in 1 2 3; do
  get "$route/$account/balance"
  [[ $status == 503 || $status == 504 ]] || fail "expected 503 or 504, got $status"
  awk -v s="$seconds" 'BEGIN { exit !(s < 4) }' || fail "the answer took $seconds s, the limit is 4 s"
  echo "PASS: $status after $seconds s"
done
compose start ledger
started=$SECONDS
await "$route/$account/balance" 200 120
echo "PASS: the route recovered $((SECONDS - started)) s after the ledger was started"

echo "Test 6: PostgreSQL is stopped"
compose stop postgres
await "$ledger_ops/readyz" 503 30
expect "$ledger_ops/livez" 200 "ledger /livez without PostgreSQL"
expect "$edge_ops/livez" 200 "edge-api /livez without PostgreSQL"
echo "PASS: /livez is 200 on both services, and /readyz on ledger is 503"
compose start postgres
started=$SECONDS
await "$ledger_ops/readyz" 200 120
await "$route/$account/balance" 200 60
echo "PASS: the ledger and the route recovered $((SECONDS - started)) s after PostgreSQL was started"

echo "Smoke checks passed."
