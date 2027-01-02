# Telemetry

The Compose profile `obs`. `make up` starts it with the rest of the stack. Why these parts:
[ADR-0015](../../docs/adr/0015-observability-with-opentelemetry-and-grafana.md).

## What runs

| Container | Does | Configuration | Memory limit |
|---|---|---|---|
| `otel-collector` | Takes OTLP from the services and passes it on | [`collector/`](collector/config.yaml) | 128 MB |
| `tempo` | Stores traces for 7 days | [`tempo/`](tempo/tempo.yaml) | 192 MB |
| `prometheus` | Stores metrics for 7 days | [`prometheus/`](prometheus/prometheus.yml) | 192 MB |
| `loki` | Stores logs for 7 days | [`loki/`](loki/loki.yaml) | 192 MB |
| `grafana` | Shows all three | [`grafana/provisioning/`](grafana/provisioning/datasources/datasources.yaml) | 256 MB |

Only Grafana has a port on the host, on 127.0.0.1. `make down` removes the stored data.

## How data flows

```mermaid
flowchart LR
    EDGE["edge-api<br/>OpenTelemetry Go SDK"]
    LEDGER["ledger<br/>OpenTelemetry Java agent"]
    COL["otel-collector"]
    TEMPO["tempo"]
    PROM["prometheus"]
    LOKI["loki"]
    GRAF["grafana"]

    EDGE -->|"OTLP over HTTP"| COL
    LEDGER -->|"OTLP over HTTP"| COL
    COL -->|"traces, OTLP"| TEMPO
    COL -->|"metrics, remote write"| PROM
    COL -->|"logs, OTLP"| LOKI
    TEMPO --> GRAF
    PROM --> GRAF
    LOKI --> GRAF
```

- Metrics are pushed to Prometheus with remote write. All three signals then move the same way, and Prometheus needs
  no list of what to scrape.
- The services send their logs over OTLP and also write them as JSON to standard output. Nothing reads the container
  log files.
- The services export only when `OTEL_EXPORTER_OTLP_ENDPOINT` is set. `tools/up.sh` sets it when it starts `obs`.
  With `make up-core` it is empty, and the ledger runs without the Java agent.

## Find a trace in Grafana

Open <http://127.0.0.1:3000> (the port is `ATLAS_GRAFANA_PORT`). There is no login.

1. Make a request, for example the `curl` line that `make up` prints.
2. Open **Explore** and choose the data source **Tempo**.
3. Choose the **TraceQL** query type and run:

   ```
   { resource.service.name = "edge-api" && span.http.route = "/dev/v1/accounts/{accountId}/balance" }
   ```

4. Open a trace. It has the request in `edge-api`, its gRPC call, the call in `ledger` and the SQL query.

- A span's **Logs** link shows that service's log lines of the same trace. A successful request writes none.
- A log line in Loki has a **Trace** link back.
- The container health check calls the ledger's `/readyz` every 10 seconds, and it queries the database. Each call
  is a short trace of its own, named `GET /readyz`.

Every answer of `edge-api` has an `X-Trace-Id` header. Paste its value into the **TraceQL** query field to open that
request's trace. An error body has the same value in `trace_id`.

`make trace-check` asserts the path of one request. It finds the trace in Tempo by that header. It also fails when Loki
has no log line of `edge-api` or `ledger`, or Prometheus has no request duration of `edge-api`.

## Deliberately missing

- No dashboards.
- No alerts.
- No login. Anyone on this machine can read the telemetry. The identity provider arrives in milestone 3.
- The Collector's and the stores' own metrics are not collected.
