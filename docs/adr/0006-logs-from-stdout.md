# 6. Logs are read from stdout; the OTLP log push can be switched off

Status: accepted (2026-12-22; platform decisions OB-7 and I-23).

## Context

In the cluster a node collector reads the containers' stdout and stderr. The service also pushed every Log4j2 record over OTLP, so each line would be stored twice. The console check of 2026-12-04 (P1-08) also found lines that were not JSON or not safe to store: the JVM's `Picked up JAVA_TOOL_OPTIONS: ...` on every start, the Pyroscope agent's `[INFO] Profiling started` and `[ERROR] Error uploading snapshot: 422 ...`, severity `fatal`, the search words of the visitor in `context_keys=[...]`, and exceptions logged without their type or stack.

## Decision

- `OTEL_LOGS_EXPORTER=none` stops the OTLP push of the logs: no log exporter, no processor, no logger provider (the Log4j2 appender gets the no-op OpenTelemetry). Traces, metrics and profiles are not affected; unset (or `otlp`) pushes as before. Any other value gives a warning and pushes.
- Every line the process writes itself is one JSON object: the Pyroscope agent logs through its logger API into Log4j2 (`PyroscopeLog`), the JVM flags are default options of the start script (`bin/AdService`) instead of `JAVA_TOOL_OPTIONS` (the JVM prints a notice for that variable only), `java.util.logging` was already bridged.
- Severity is one of `debug`, `info`, `warning`, `error`: Log4j `FATAL` is written as `error` and `TRACE` as `debug`.
- A line that carries an exception has `error` (the message), `error_type` (the class) and `stack` (the stack trace as one string inside the object). Strings are cut at 8000 characters, so a line stays below the 16 KiB at which container runtimes split it; for a very deep stack the end (`Caused by`) can be what is lost.
- The context keys of `GetAds` are never logged, only their number and the ids of the served ads.

## Consequences

- What the JVM itself writes is still plain text and multi-line: `Terminating due to java.lang.OutOfMemoryError` (exit code 3 with `-XX:+ExitOnOutOfMemoryError`) and the thread dump after `SIGQUIT`. The node collector has to join them (start patterns `^Terminating due to` and `^Full thread dump`).
- With the push off, a stack without a node collector shows the logs only through `docker logs` / `kubectl logs`.
- The chart must not set `JAVA_TOOL_OPTIONS` any more (the flags are in the image); otherwise the notice is printed again.
- Library errors that carry an exception (for example a failed OTLP export while the collector is away) now carry `error_type` and `stack` too: such a line is about 1.5 KB instead of 0.3 KB.
