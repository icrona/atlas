#!/usr/bin/env bash
# "make trace-check": acceptance test 5 of milestone 1, against the stack that "make up" started. It also checks that
# logs and metrics arrive. It asks Tempo, Loki and Prometheus through Grafana's data source proxy, so they need no
# published port.
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile core --profile obs "$@"; }

account=00000000-0000-7000-8000-000000000001
route='/dev/v1/accounts/{accountId}/balance'
# How long a request, a trace, a log line or a metric may take to show up.
limit=60

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

address() {
  local hostport
  hostport=$(compose port "$1" "$2") && [[ -n $hostport ]] || fail "$1 is not running. Run 'make up' first."
  echo "http://$hostport"
}
api=$(address edge-api 8080)
proxy=$(address grafana 3000)/api/datasources/proxy/uid
tempo=$proxy/tempo

# call [curl options]: asks for the balance until it answers 200, and sets $trace_id to the X-Trace-Id of that answer.
# A service that has just started may be slow once.
call() {
  local deadline=$((SECONDS + limit)) status
  until status=$(curl --silent --noproxy '*' --max-time 10 --output /dev/null --dump-header "$work/headers" \
    --write-out '%{http_code}' "$@" "$api${route/\{accountId\}/$account}") && [[ $status == 200 ]]; do
    ((SECONDS < deadline)) || fail "the balance route did not answer 200 within $limit s; last answer $status"
    sleep 1
  done
  trace_id=$(tr -d '\r' <"$work/headers" | awk -F': *' 'tolower($1) == "x-trace-id" { print $2 }')
  [[ $trace_id =~ ^[0-9a-f]{32}$ ]] || fail "X-Trace-Id is '$trace_id', not 32 hex digits"
}

# await_trace <trace id> <what to check> [caller trace id]: waits until Tempo has the trace and it passes the check.
await_trace() {
  local deadline=$((SECONDS + limit)) seen=false
  : >"$work/why"
  while ((SECONDS < deadline)); do
    # Tempo answers 404 until the first spans are in.
    if curl --silent --fail --noproxy '*' --max-time 10 "$tempo/api/traces/$1" >"$work/trace"; then
      seen=true
      # The spans of a trace arrive one batch at a time, so an incomplete trace is tried again.
      if python3 -I "$work/check.py" "$work/trace" "$2" "$1" "${3:-}" >"$work/out" 2>"$work/why"; then
        cat "$work/out"
        return
      fi
    fi
    sleep 2
  done
  if [[ $seen == false ]]; then
    fail "Tempo had no trace $1 within $limit s"
  fi
  fail "trace $1 did not pass within $limit s: $(tail -1 "$work/why")"
}

# await_series <what is missing> <URL> [curl options]: waits until a Loki or Prometheus query has a result.
await_series() {
  local deadline=$((SECONDS + limit)) what=$1 url=$2
  shift 2
  until curl --silent --fail --noproxy '*' --max-time 10 --get "$url" "$@" >"$work/series" &&
    python3 -I -c 'import json, sys
sys.exit(0 if json.load(open(sys.argv[1]))["data"]["result"] else 1)' "$work/series" 2>/dev/null; do
    ((SECONDS < deadline)) || fail "$what within $limit s"
    sleep 2
  done
}

cat >"$work/check.py" <<'PY'
import base64, json, sys

path, check, trace_id, caller = sys.argv[1:5]


def value(v):
    return next(iter(v.values()), None)


spans = {}
for batch in json.load(open(path))["batches"]:
    resource = {a["key"]: value(a["value"]) for a in batch["resource"]["attributes"]}
    for scope in batch["scopeSpans"]:
        for span in scope["spans"]:
            span["service"] = resource.get("service.name")
            span["attrs"] = {a["key"]: value(a["value"]) for a in span.get("attributes", [])}
            spans[span["spanId"]] = span


def need(found, what):
    if not found:
        sys.exit(what)
    return found[0]


def kind(service, suffix):
    return [s for s in spans.values() if s["service"] == service and s.get("kind", "").endswith(suffix)]


def ancestors(span):
    while span.get("parentSpanId") in spans:
        span = spans[span["parentSpanId"]]
        yield span


server = need(kind("edge-api", "SERVER"), "no server span from edge-api")
if check == "path":
    client = need(kind("edge-api", "CLIENT"), "no gRPC client span from edge-api")
    rpc = need(kind("ledger", "SERVER"), "no server span from ledger")
    queries = [s for s in kind("ledger", "CLIENT") if {"db.system", "db.system.name"} & set(s["attrs"])]
    query = need([s for s in queries if "accounts" in s["name"]], "no database query span from ledger")
    if client not in list(ancestors(rpc)):
        sys.exit("the ledger's server span is not under the call from edge-api")
    if rpc not in list(ancestors(query)):
        sys.exit("the query span is not under the ledger's server span")
    print(f"PASS: one trace, {trace_id}, with {len(spans)} spans:")
    for span in (server, client, rpc, query):
        print(f"        {span['service']:<9} {span['kind'].replace('SPAN_KIND_', ''):<7} {span['name']}")
else:
    links = [base64.b64decode(link["traceId"]).hex() for link in server.get("links", [])]
    if trace_id == caller:
        sys.exit("the caller's trace id was used")
    if server.get("parentSpanId"):
        sys.exit("the server span has a parent")
    if caller not in links:
        sys.exit(f"no link to the caller's trace; links: {links}")
    print(f"PASS: the caller sent trace {caller}; edge-api started {trace_id} and links to the caller's")
PY

echo "Test 5: one request is one trace, found by its X-Trace-Id"
call
await_trace "$trace_id" path

echo "A caller's own traceparent"
caller=$(python3 -I -c 'import secrets; print(secrets.token_hex(16))')
call --header "traceparent: 00-$caller-$(python3 -I -c 'import secrets; print(secrets.token_hex(8))')-01"
await_trace "$trace_id" link "$caller"

status=$(curl --silent --noproxy '*' --max-time 10 --output /dev/null --write-out '%{http_code}' \
  "$tempo/api/traces/$caller") || true
[[ $status == 404 ]] || fail "Tempo answered $status for the caller's trace id; expected no such trace"
echo "PASS: Tempo has no trace under the caller's id"

echo "Logs in Loki"
# A successful request writes no log line, so the window is all that Loki keeps: 7 days. The lines of the start count.
for service in edge-api ledger; do
  await_series "Loki had no log line of $service" "$proxy/loki/loki/api/v1/query_range" \
    --data-urlencode "query={service_name=\"$service\"}" \
    --data-urlencode "start=$(($(date +%s) - 604800))" --data-urlencode "limit=1"
  echo "PASS: Loki has log lines of $service"
done

echo "Metrics in Prometheus"
# The Collector's remote write makes "job" from service.name and adds the unit and "_count" to the metric's name.
await_series "Prometheus had no HTTP server duration of edge-api" "$proxy/prometheus/api/v1/query" \
  --data-urlencode 'query=http_server_request_duration_seconds_count{job="edge-api"}'
echo "PASS: Prometheus has the HTTP server duration of edge-api"

echo "Trace checks passed."
