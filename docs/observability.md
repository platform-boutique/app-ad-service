# Observability

| Signal | Implementation | Destination |
|---|---|---|
| **Traces** | OpenTelemetry SDK, OTLP/gRPC span exporter (`BatchSpanProcessor`); inbound spans from the `opentelemetry-grpc-1.6` server interceptor; W3C `traceparent` propagation; parent-based always-on sampling | `OTEL_EXPORTER_OTLP_ENDPOINT` → Alloy → Tempo |
| **Metrics** | OTel SDK instruments in `Metrics.java`, pushed by a `PeriodicMetricReader` over OTLP/gRPC every 15 s (replaces the old Micrometer/Prometheus endpoint) | Alloy → Mimir |
| **Logs** | Log4j2 `JsonTemplateLayout`: the standard Everly JSON shape (`timestamp`, `severity`, `message`, `service`, `version`, `trace_id`, `span_id`, and on exceptions `error`, `error_type`, `stack`) to stdout, plus the OpenTelemetry appender (OTLP/gRPC) unless `OTEL_LOGS_EXPORTER=none`. The Pyroscope agent's own messages and `java.util.logging` go through the same logger. The search words (`context_keys`) are never logged | stdout → node collector → Loki (cluster); OTLP → Alloy → Loki (local stack) |
| **Profiles** | Pyroscope Java agent (`ITIMER`), pushed to `PYROSCOPE_ADDR`, tags `service_name`, `version`, `environment` | Alloy `:4040` → Pyroscope |

Metric names: `rpc_server_duration_seconds_{bucket,count,sum}` (explicit buckets 1 ms … 10 s), `rpc_server_requests_total`, `rpc_server_active_requests`, labelled `rpc_system`, `rpc_service`, `rpc_method`, `rpc_grpc_status_code`. The gRPC instrumentation library additionally emits `rpc_server_duration_milliseconds_*` (unused by the dashboard).

`build_info{service,version,commit}` = 1 (OTLP). JVM runtime metrics: `jvm.memory.*`, `jvm.gc.*`, `jvm.thread.count`, `jvm.class.*`, `jvm.cpu.*`. There is no scrape endpoint: this service delivers RED metrics over OTLP.

Log lines carry `trace_id` / `span_id` only while a span is active; `LogShapeTest` pins the shape. Field list and an example: README section "Observability". `severity` is `debug`, `info`, `warning` or `error` (Log4j `FATAL` is written as `error`, `TRACE` as `debug`). A line with an exception has `error` (message), `error_type` (class) and `stack` (the stack trace as one string, newlines escaped by the JSON encoder); a string is cut at 8000 characters. Decision: [ADR 6](adr/0006-logs-from-stdout.md).

**Not JSON, written by the JVM itself:** `Terminating due to java.lang.OutOfMemoryError: Java heap space` (one line on stdout, exit code 3, because of `-XX:+ExitOnOutOfMemoryError`) and the multi-line `Full thread dump ...` after `SIGQUIT` (stdout, about 150 lines). App code cannot turn them into JSON; the node collector has to join them (start patterns `^Terminating due to` and `^Full thread dump`). Nothing else is written outside the JSON shape.

Ad counters: `ads_impressions_total{ad_id}` and `ads_clicks_total{ad_id}`.

Every series carries `job="ad-service"` (from `service.name`) and `instance=<pod name>` (`service.instance.id`), which is what the Grafana dashboards select on. Logs land in Loki with `service_name="ad-service"` and trace/span ids, so a log line links to its trace.

The Pyroscope agent extracts a native library into `/tmp` and loads it, so `/tmp` must be writable **and executable** (an `emptyDir` is; a `noexec` tmpfs is not).

## Switches

Telemetry is off unless `OTEL_EXPORTER_OTLP_ENDPOINT` is a valid absolute http(s) URL; `OTEL_SDK_DISABLED=true` forces it off; `OTEL_LOGS_EXPORTER=none` stops only the log push (traces, metrics and profiles continue); profiling needs `PYROSCOPE_ADDR`. Details: [configuration](configuration.md).
