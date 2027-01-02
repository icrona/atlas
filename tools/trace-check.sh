#!/usr/bin/env bash
# "make trace-check": acceptance test 5 of milestone 1, against the stack that "make up" started. It asks Tempo through
# Grafana's data source proxy, so Tempo needs no published port.
set -euo pipefail

cd "$(dirname "$0")/.."

compose() { tools/compose.sh --profile core --profile obs "$@"; }

account=00000000-0000-7000-8000-000000000001
route='/dev/v1/accounts/{accountId}/balance'
# How long a request or a trace may take to show up.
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
tempo=$(address grafana 3000)/api/datasources/proxy/uid/tempo

# call [curl options]: asks for the balance until it answers 200. A service that has just started may be slow once.
call() {
  local deadline=$((SECONDS + limit)) status
  until status=$(curl --silent --noproxy '*' --max-time 10 --output /dev/null --write-out '%{http_code}' \
    "$@" "$api${route/\{accountId\}/$account}") && [[ $status == 200 ]]; do
    ((SECONDS < deadline)) || fail "the balance route did not answer 200 within $limit s; last answer $status"
    sleep 1
  done
}

# search <TraceQL> <since, Unix seconds>: prints the ids of the matching traces, one per line.
search() {
  curl --silent --show-error --fail --noproxy '*' --max-time 10 --get "$tempo/api/search" \
    --data-urlencode "q=$1" --data-urlencode "start=$2" --data-urlencode "end=$(($(date +%s) + 60))" \
    --data-urlencode "limit=20" >"$work/search" || return 0
  python3 -I -c 'import json, sys
for trace in json.load(open(sys.argv[1])).get("traces") or []:
    print(trace["traceID"].rjust(32, "0"))' "$work/search"
}

# await_trace <TraceQL> <since> <what to check> [caller trace id]: waits for a matching trace that passes the check.
await_trace() {
  local deadline=$((SECONDS + limit)) id seen=0
  : >"$work/why"
  while ((SECONDS < deadline)); do
    for id in $(search "$1" "$2"); do
      seen=$((seen + 1))
      curl --silent --show-error --fail --noproxy '*' --max-time 10 "$tempo/api/traces/$id" >"$work/trace" || continue
      # The spans of a trace arrive one batch at a time, so an incomplete trace is tried again.
      if python3 -I "$work/check.py" "$work/trace" "$3" "$id" "${4:-}" >"$work/out" 2>"$work/why"; then
        cat "$work/out"
        return
      fi
    done
    sleep 2
  done
  if ((seen == 0)); then
    fail "Tempo had no trace matching $1 within $limit s"
  fi
  fail "no matching trace passed within $limit s: $(tail -1 "$work/why")"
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

echo "Test 5: one request is one trace"
echo "NOTE: the trace is found by searching. Finding it by the X-Trace-Id response header is pending: the header is"
echo "      left for the repository owner to build."

since=$(($(date +%s) - 1))
call
await_trace "{ resource.service.name = \"edge-api\" && span.http.route = \"$route\" } && { resource.service.name = \"ledger\" }" \
  "$since" path

echo "A caller's own traceparent"
caller=$(python3 -I -c 'import secrets; print(secrets.token_hex(16))')
since=$(($(date +%s) - 1))
call --header "traceparent: 00-$caller-$(python3 -I -c 'import secrets; print(secrets.token_hex(8))')-01"
await_trace "{ link:traceID = \"$caller\" }" "$since" link "$caller"

status=$(curl --silent --noproxy '*' --max-time 10 --output /dev/null --write-out '%{http_code}' \
  "$tempo/api/traces/$caller") || true
[[ $status == 404 ]] || fail "Tempo answered $status for the caller's trace id; expected no such trace"
echo "PASS: Tempo has no trace under the caller's id"

echo "Trace checks passed."
