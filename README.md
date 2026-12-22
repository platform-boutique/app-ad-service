# ad-service

A gRPC service that serves contextual advertisements for the platform-demo e-commerce platform (demo store brand: Everly). It returns ads read from a JSON config, matched against the department ids, product categories and search words the frontend sends (at most two per call, rotating), falling back to two random ads when no context is given or nothing matches. It also counts impressions and clicks per ad. It has no downstream dependencies and is called only by `frontend`.

Part of the [platform-demo](https://github.com/platform-boutique) platform — microservices, observability (LGTM stack), GitOps (Argo CD), policy enforcement (Kyverno), infrastructure provisioning (Crossplane) and an internal developer portal (Backstage). See the master `README.md` in the platform-demo root for the whole-system view.

## At a glance

| | |
|---|---|
| **Language / runtime** | Java 21 (Eclipse Temurin), Gradle, gRPC-Java |
| **Image** | `mladenovskistefan/ad-service` |
| **Protocol / port** | gRPC (HTTP/2, plaintext) on `9555` |
| **Metrics** | Pushed over OTLP/gRPC to Alloy → Mimir every 15 s (no scrape endpoint). Dashboard names: `rpc_server_duration_seconds_{bucket,count,sum}`, `rpc_server_requests_total`, `rpc_server_active_requests` |
| **Health** | Standard `grpc.health.v1.Health/Check` on `9555` (always `SERVING` once the server has started) |
| **State** | Ads come from a JSON config (bundled `ads.json` or the file named by `ADS_CONFIG`). Impression/click counters live in memory, per process |
| **Depends on** | Nothing (optional: OTLP collector, Pyroscope) |
| **Called by** | `frontend` (with a 100 ms client-side deadline) |
| **gRPC reflection** | Enabled (v1 and v1alpha): `grpcurl -plaintext localhost:9555 list` works without the proto files |

## API

Package `hipstershop`, service `AdService` ([`src/main/proto/ad.proto`](src/main/proto/ad.proto)). All changes to the proto are additive; callers that send no keys and ignore the new fields behave as before.

| Method | Request | Response | Behaviour |
|---|---|---|---|
| `GetAds` | `AdRequest{ repeated string context_keys }` | `AdResponse{ repeated Ad ads }` (`Ad{ redirect_url, text, id }`) | Matches the keys against the configured ads (rules below) and returns **up to 2** of them, rotating so successive calls show different ads. If nothing matched (no keys, or only unknown keys), returns 2 **different** random ads from the whole catalog. Every returned ad counts as one impression. |
| `RecordClick` | `RecordClickRequest{ string ad_id }` | `RecordClickResponse{}` | Counts one click on the ad. `NOT_FOUND` for an id that is not in the config, `INVALID_ARGUMENT` for an empty id. |
| `GetAdStats` | `GetAdStatsRequest{}` | `GetAdStatsResponse{ repeated AdStat stats }` (`AdStat{ ad_id, impressions, clicks }`) | One entry per configured ad, in config order, including ads with zero counts. |

`Ad.id` (field 3) is new; it is what `RecordClick` takes. The counters are **per process, in memory**: they restart from zero with the process and are not shared between replicas (see Known limitations). They are also exported as the metrics `ads_impressions_total{ad_id}` and `ads_clicks_total{ad_id}` (OTLP, same pipeline as the `rpc_server_*` metrics).

### Ad config

The ads are a JSON array. The bundled default is [`src/main/resources/ads.json`](src/main/resources/ads.json); set `ADS_CONFIG` to the path of a file to use that file **instead** (not merged).

```json
[
  {
    "id": "women-1",
    "text": "Dresses and tops at Everly. Browse the women's collection.",
    "redirect_url": "/?category=women",
    "departments": ["women"],
    "keywords": ["clothing", "footwear", "tops"]
  },
  {
    "id": "search-dresses",
    "text": "Dress up: dresses, gowns and skirts at Everly.",
    "redirect_url": "/?category=women",
    "keywords": ["dress", "dresses", "skirt"]
  }
]
```

| Field | Required | Rules |
|---|---|---|
| `id` | yes | unique in the file; lower-case letters, digits, `.`, `_`, `-` (starts with a letter or digit) |
| `text` | yes | non-blank string |
| `redirect_url` | yes | a path starting with `/` (not `//`) or an `http(s)://` URL; anything else (`javascript:` ...) is rejected |
| `departments` | no | array of department ids from `women, men, accessories, beauty, home, kitchen, sports`, no duplicates |
| `keywords` | no | array of lower-case words (`a-z`, `0-9`, `_`, `-`; no spaces), no duplicates |

An ad needs at least one department or keyword. Validation is strict: invalid JSON, a top-level value that is not a non-empty array, an unknown field, a missing or wrongly typed field, a duplicate id and the rules above all make the process **exit with status 1 at start**, printing the file and the ad (`ad #<index>`, id) that is wrong. It never serves a partial config. An `ADS_CONFIG` path that cannot be read fails the same way (there is no silent fallback to the bundled ads).

The bundled config has **two ads per department** (14, ids `<department>-1`, `<department>-2`, `redirect_url` `/?category=<department id>`) plus **three keyword ads** with no department (`search-dresses`, `search-gifts`, `search-running`, linking to the women, beauty and sports category pages). The 14 department ads carry as keywords the type words / source categories that the product catalog puts into a product's `categories`:

| Department id | Keywords of its ads (type words / source categories from the catalog seed data) |
|---|---|
| `women` | `tops`, `bags`, `womens-dresses`, `womens-shoes`, `womens-bags`, and the shared `clothing`, `footwear` |
| `men` | `mens-shirts`, `mens-shoes`, and the shared `clothing`, `footwear` |
| `accessories` | `jewellery`, `watches`, `sunglasses`, `mens-watches`, `womens-watches`, `womens-jewellery` |
| `beauty` | `fragrances`, `makeup`, `skin-care` |
| `home` | `decor`, `furniture`, `home-decoration` |
| `kitchen` | `kitchen-accessories` |
| `sports` | `sports-accessories` |

### Matching and rotation

- Keys are trimmed and compared case-insensitively; blank keys are ignored. Matching is on whole keys: `dress` does not match `dresses` or `dress shoes` (the frontend sends one search word per key).
- An ad matches a key if the key is one of its `departments` or one of its `keywords`.
- **A key that names a department takes precedence.** If at least one ad matches by department, only the ads matched by department are used. A product's `categories` starts with its department (e.g. `["men","footwear","mens-shoes"]`), so a men's shoe gets the `men` ads and not also the `women` ads through the shared word `footwear`. Only when no key names a department are the keyword matches used (search pages send plain words; `footwear` alone matches the women and men ads).
- The matches are taken in config order without duplicates. If there are more than two, the response contains two of them: the start position is a process-wide counter (one tick per `GetAds` call that matched something) modulo the number of matches, wrapping around, so successive calls cycle through all matches. With exactly two matches both are returned and only their order alternates; with one, that one.
- No match, no keys or only blank keys: two different random ads from the whole config (one if the config has a single ad).

This changes one earlier behaviour: a cart with several departments used to get the ads of all of them; it now gets two.

The keywords of the bundled ads were taken from the distinct `categories` values of the 117 products in `product-catalog-service` `data/seed/products.json` (as of 2026-10-27); `AdsMapTest` checks that each of those values yields an ad. New categories in the catalog need a keyword in the config, otherwise those products fall back to random ads.

## Configuration

All configuration is via environment variables. Nothing is required; every variable has a default.

| Variable | Default | Description |
|---|---|---|
| `PORT` | `9555` | gRPC listen port |
| `ADS_CONFIG` | unset (bundled `ads.json`) | Path of a JSON ad config that replaces the bundled one (schema above). Invalid or unreadable = the process exits 1 at start |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | unset (telemetry off) | OTLP/**gRPC** endpoint for **traces, metrics and logs** (logs: see `OTEL_LOGS_EXPORTER`): an absolute http(s) URL, e.g. `http://alloy.monitoring.svc.cluster.local:4317`. Telemetry is on iff this is a valid URL; empty or malformed (`alloy:4317`, `ftp://...`) means off with one warning, never a crash. The legacy `COLLECTOR_SERVICE_ADDR` is **removed** |
| `OTEL_LOGS_EXPORTER` | unset (`otlp`) | `none` (trimmed, any case): the logs are not pushed over OTLP, they are on stdout only; traces, metrics and profiles are not affected. In the cluster `none`, where a node collector reads stdout. Unset or `otlp`: pushed; any other value gives one warning and pushes. Only read when telemetry is on |
| `OTEL_SDK_DISABLED` | unset | `true` (trimmed, case-insensitive) forces all telemetry and profiling off even if endpoints are set |
| `ENABLE_PROFILING` | unset | `0` forces profiling off; `1` alone starts nothing (profiling needs `PYROSCOPE_ADDR`). The legacy `ENABLE_TRACING` is **removed** (the compose files still set it; it is ignored here) |
| `OTEL_METRIC_EXPORT_INTERVAL` | `15000` | Milliseconds between metric pushes |
| `OTEL_SERVICE_NAME` | `ad-service` | `service.name`, the `service` log field and the Pyroscope `service_name`; becomes the Prometheus `job` and the Loki `service_name`; keep the default, dashboards depend on it |
| `SERVICE_VERSION` | jar manifest `Implementation-Version` (build property `-PappVersion`, default `dev`) | `service.version`, the `version` log field, the `build_info` metric and the Pyroscope `version` tag |
| `SERVICE_COMMIT` | `unknown` | `commit` in the `starting` log line and in the `build_info` metric (set by the image build from the `SERVICE_COMMIT` build arg) |
| `DEPLOYMENT_ENVIRONMENT` | `local` | `deployment.environment` resource attribute and the Pyroscope `environment` tag |
| `LOG_LEVEL` | `info` | `trace`, `debug`, `info`, `warn`/`warning`, `error`, `fatal`; anything else = `info`. The written `severity` is always `debug`, `info`, `warning` or `error` (`trace` is written as `debug`, `fatal` as `error`) |
| `OTEL_EXPORTER_OTLP_HEADERS` (also `_TRACES_` / `_METRICS_` / `_LOGS_HEADERS`) | unset | Extra headers on every OTLP export, `key1=value1,key2=value2` with percent-encoded values (tenant or auth, FUT-02). The signal-specific variable replaces the general one for its signal. Values are never logged |
| `OTEL_EXPORTER_OTLP_CERTIFICATE`, `OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE`, `OTEL_EXPORTER_OTLP_CLIENT_KEY` (also with `_TRACES_` / `_METRICS_` / `_LOGS_`) | unset | PEM files: the CA that signs the collector certificate, and for mutual TLS the client certificate and its PKCS#8 key. An unreadable file is logged by path and ignored (the default trust store stays; this never weakens the connection). Used with an `https://` endpoint |
| `OTEL_EXPORTER_OTLP_PROTOCOL`, `OTEL_RESOURCE_ATTRIBUTES`, `OTEL_TRACES_SAMPLER`(`_ARG`) | not read | OTLP/gRPC and parent-based always-on sampling are fixed in `Telemetry.java`; `service.namespace` is always `everly` |
| `PYROSCOPE_ADDR` | unset (profiling off) | Profiles use the Pyroscope SDK push protocol (**not** OTLP). Point it at Alloy (`http://alloy.monitoring.svc.cluster.local:4040`), which forwards to Pyroscope, or directly at Pyroscope. There is no default address |

**JVM flags** are not environment variables of the service: `-XX:MaxRAMPercentage=60` and `-XX:+ExitOnOutOfMemoryError` are the default options of the start script `bin/AdService` (`build.gradle`, task `adService`). `JAVA_OPTS` (read after them, so it wins) adds or overrides flags. Do not set `JAVA_TOOL_OPTIONS`: the JVM prints `Picked up JAVA_TOOL_OPTIONS: ...` on stderr at every start, a line that is not JSON.

Notes:

- Telemetry is **pushed**, not scraped: traces, metrics and logs share one OTLP/gRPC endpoint (Alloy); profiles go to Pyroscope (via Alloy). `service.instance.id` is the pod hostname, so replicas stay distinct in Mimir.
- The former Prometheus endpoint (`METRICS_PORT`) no longer exists. Logs go to stdout as JSON (shape below) and, unless `OTEL_LOGS_EXPORTER=none`, are additionally exported over OTLP with trace ids.
- With no (or an invalid) endpoint, telemetry is off: no exporters, no background connections. With an endpoint that is not reachable the service still starts and serves; exporters are asynchronous with bounded queues (2048 records, dropped when full) and a 3 s deadline per export, export errors appear as (throttled) JSON lines. On SIGTERM the server gets 3 s to finish in-flight calls, telemetry up to 5 s to flush.

## Container image

Multi-stage [`Dockerfile`](Dockerfile):

| Stage | Base | What happens |
|---|---|---|
| builder | `eclipse-temurin:21-jdk-alpine` | installs `libc6-compat` (needed by `protoc-gen-grpc-java` on musl), resolves deps, `./gradlew installDist` |
| runtime | `eclipse-temurin:21-jre-alpine` | copies `build/install/hipstershop`, runs as `10001:10001` |

- **Entrypoint:** `bin/AdService` (working dir `/app`). The JVM flags `-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError` are default options of this start script; `JAVA_OPTS` and `AD_SERVICE_OPTS` come after them and win. `JAVA_TOOL_OPTIONS` is not used and must not be set: the JVM prints a plain-text `Picked up JAVA_TOOL_OPTIONS` line for it at every start.
- **User:** numeric `USER 10001:10001` (`appuser`/`appgroup`, created with these fixed ids; `id` in the container prints `uid=10001(appuser) gid=10001(appgroup)`). Build args `SERVICE_VERSION` (default `dev`) and `SERVICE_COMMIT` (default `unknown`) set the OCI labels `version`/`revision` (plus `source`, `licenses=Apache-2.0`) and the ENV of the same names.
- **EXPOSE:** `9555`.
- **Docker `HEALTHCHECK`:** exec form (no shell, nc or curl): `java -cp "/app/lib/*" hipstershop.HealthCheck` asks the local server for its standard `grpc.health.v1` status and exits 0 only for `SERVING` (`PORT` honoured, default 9555; heap capped at 32 MB for the probe). It starts a JVM every 10 s (about 1.2 to 1.7 s wall time, about 79 MB peak memory per run, measured 2026-11-22: `docs/operations.md`, `docs/adr/0003-healthcheck-runs-a-jvm-in-exec-form.md`). Kubernetes ignores it and uses gRPC probes (below).
- **Image size:** 109 MB (`docker image inspect`, built 2026-11-22 for linux/amd64; `docker images` lists the same image as 363 MB).
- **`RUN apk upgrade --no-cache`** in the runtime stage pulls Alpine security fixes published after the `eclipse-temurin:21-jre-alpine` base was built (the image scan failed on a fixable HIGH finding in `brotli-libs`). This makes builds non-reproducible over time by design; the scan is the reason it is there.
- **Base images** are pinned by digest (`@sha256:`, IMG-01); Dependabot (monthly) proposes new ones. The image is `linux/amd64` only.
- **Build context:** the service root with a [`.dockerignore`](.dockerignore) that keeps `.git`, `build/`, `.gradle/`, IDE files, keys and docs out of the context (the image build needs `gradlew`, `gradle/`, `build.gradle`, `settings.gradle` and `src/`).

## Kubernetes deployment notes

Everything a Helm chart for this service needs to know.

**Workload:** stateless `Deployment`. Safe to run multiple replicas (no shared state). Note that gRPC connections from `frontend` are long-lived HTTP/2 and a plain `ClusterIP` Service balances per *connection*, not per request — see "gRPC load balancing" in the master README.

**Ports to declare**

| Name | Port | Protocol | Expose via Service? |
|---|---|---|---|
| `grpc` | `9555` | TCP (HTTP/2) | Yes — `frontend` dials `ad-service:9555` |

**Service DNS name expected by callers:** `ad-service` (`frontend` is configured with `AD_SERVICE_ADDR=ad-service:9555`; use the FQDN `ad-service.<namespace>.svc.cluster.local:9555` if frontend lives in another namespace).

**Probes** (JVM start takes a few seconds)

```yaml
startupProbe:        # generous: JVM + Pyroscope agent init
  grpc: { port: 9555 }
  periodSeconds: 3
  failureThreshold: 30
readinessProbe:
  grpc: { port: 9555 }
  periodSeconds: 5
livenessProbe:
  grpc: { port: 9555 }
  periodSeconds: 10
  failureThreshold: 3
```

`grpc:` probes work because the standard health service is registered (empty service name `""`). 

**Security context** (recommended)

```yaml
securityContext:
  runAsNonRoot: true
  runAsUser: 10001
  runAsGroup: 10001
  allowPrivilegeEscalation: false
  capabilities: { drop: ["ALL"] }
  readOnlyRootFilesystem: true   # verified — needs an emptyDir at /tmp that allows exec (Pyroscope native library)
```

**Resources** — requests sized from measured idle usage in the test stack (see the chart's `values.yaml` for limits):

```yaml
resources:
  requests: { cpu: 100m, memory: 192Mi }
  limits:   { cpu: "1", memory: 512Mi }
```

The JVM sizes its heap from the container limit (default 25 %); the image sets `-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError` itself (start script, see Configuration). **The chart must not set `JAVA_TOOL_OPTIONS`** (`env.JAVA_TOOL_OPTIONS` in `values.yaml`): the JVM prints `Picked up JAVA_TOOL_OPTIONS: ...` on stderr for it at every start, a line that is not JSON. Remove that entry when the image of this change is deployed.

**Logs:** set `OTEL_LOGS_EXPORTER=none` in the chart's `env` where a node collector reads stdout, so each line is stored once; traces, metrics and profiles are pushed as before.

**Shutdown:** nothing to change. SIGTERM: in-flight calls get 3 s, then telemetry is flushed for at most 5 s, 8 s in all (`AdService.java` shutdown hook). That fits the chart's `terminationGracePeriodSeconds: 20` (`preStop` 5 s in the chart default, 0 in the `envs/*/common.yaml` overrides, as read on 2026-12-22); the grace period must stay above preStop + 8 s + 2 s margin = 15 s. The calls are in-memory lookups, so the 3 s drain needs no longer window.

**Config / secrets:** no secrets. All env vars are plain `ConfigMap`/`env` values.

**Telemetry:** pushed, not scraped — OTLP/gRPC to Alloy (`global.monitoring.otlpEndpoint`), profiles to Alloy `:4040`. Metrics carry `job="ad-service"` and `instance=<pod>`; no scrape annotations or `ServiceMonitor` are needed.

**Helm chart:** [`platform-demo-helm/ad-service`](https://github.com/platform-boutique/platform-demo-helm/tree/main/ad-service) (built on the shared `platform-common` library chart). It ships with HA defaults — 2 replicas,
HPA, PodDisruptionBudget, topology spread, NetworkPolicy, restricted pod security context, probes and the full env contract (see Configuration) —
and was verified under the `restricted` Pod Security Standard on the earlier local 3-node kind cluster (since retired). The platform now targets AWS EKS, where this chart has not been deployed or verified yet.

**Deployment and admission policies:** Argo CD deploys the chart from `platform-demo-helm` (`envs/<env>/values/ad-service.yaml` pins the image digest; promotion is a pull request). In the cluster Kyverno enforces, for this service: pods named `app.kubernetes.io/name: ad-service` that run under the ServiceAccount of the same name (Cilium derives the network identity from that label), an image from this repository pinned by digest and signed by our release pipeline, a read-only root filesystem, resource requests and a memory limit, readiness and liveness probes and no API token. The Helm CI evaluates the rendered chart against these policies before merge; see [`platform-demo-helm/policies`](https://github.com/platform-boutique/platform-demo-helm/tree/main/policies).

## Observability

| Signal | Implementation | Destination |
|---|---|---|
| **Traces** | OpenTelemetry SDK, OTLP/gRPC span exporter (`BatchSpanProcessor`); inbound spans from the `opentelemetry-grpc-1.6` server interceptor; W3C `traceparent` propagation; parent-based always-on sampling | `OTEL_EXPORTER_OTLP_ENDPOINT` → Alloy → Tempo |
| **Metrics** | OTel SDK instruments in `Metrics.java`, pushed by a `PeriodicMetricReader` over OTLP/gRPC every 15 s (replaces the old Micrometer/Prometheus endpoint) | Alloy → Mimir |
| **Logs** | Log4j2 `JsonTemplateLayout` (`LogShape.json`): the standard Everly JSON shape to stdout, plus the OpenTelemetry appender (OTLP/gRPC, with `trace_id`/`span_id`) unless `OTEL_LOGS_EXPORTER=none` | stdout -> node collector -> Loki (cluster); OTLP -> Alloy -> Loki (local stack) |
| **Profiles** | Pyroscope Java agent (`ITIMER`), pushed to `PYROSCOPE_ADDR`; tags `service_name`, `version`, `environment` | Alloy `:4040` → Pyroscope |

Metric names: `rpc_server_duration_seconds_{bucket,count,sum}` (explicit buckets 1 ms … 10 s), `rpc_server_requests_total`, `rpc_server_active_requests`, labelled `rpc_system`, `rpc_service`, `rpc_method`, `rpc_grpc_status_code`. The gRPC instrumentation library additionally emits `rpc_server_duration_milliseconds_*` (unused by the dashboard).

Ad counters (OTel counters, `ad_id` attribute): `ads_impressions_total` (one per ad returned by `GetAds`) and `ads_clicks_total` (one per successful `RecordClick`). They are updated next to the in-memory counters; the export to a collector was not run (the tests use a no-op SDK), only the in-process counters and RPCs were verified. `RecordClick` and `GetAdStats` also appear in the `rpc_server_*` metrics with their `rpc_method`.

Every series carries `job="ad-service"` (from `service.name`) and `instance=<pod name>` (`service.instance.id`), which is what the Grafana dashboards select on. Logs land in Loki with `service_name="ad-service"` and trace/span ids, so a log line links to its trace.

**Log shape (OBS-30).** One JSON object per line on stdout, nothing else on stdout/stderr except the two JVM messages named below (the OpenTelemetry SDK's `java.util.logging` output and the Pyroscope agent's messages are bridged into the same shape):

```json
{"timestamp":"2026-11-13T16:55:46.596Z","severity":"info","message":"Served 2 ads ([women-1, women-2]) for 1 context keys","service":"ad-service","version":"dev","trace_id":"4bf92f3577b34da6a3ce929d0e0e4736","span_id":"00f067aa0ba902b7"}
```

`timestamp` RFC3339 UTC (milliseconds), `severity` (`debug`, `info`, `warning`, `error`; Log4j `FATAL` is written as `error` and `TRACE` as `debug`), `message`, `service`, `version`; `trace_id` / `span_id` only while a span is active (the `opentelemetry-log4j-context-data` provider copies them from the current span into the Log4j thread context; the gRPC server interceptor makes the span current for the handlers); on `logger.error(msg, throwable)` (and every other level with a throwable) `error` (the exception message), `error_type` (the class) and `stack` (the stack trace as one string inside the object, cut at 8000 characters); `commit` on the `starting` line (which also carries `version`). The service has no request id. Nothing personal is logged: the lines carry ad ids and counts, and the number of context keys, never the keys themselves (they are the visitor's search words as typed). Uncaught exceptions and an invalid ad config are logged through the same layout (`error`, with `stack`). The Pyroscope agent's own messages (`Profiling started`, failed uploads) and `java.util.logging` go through Log4j2 too. What the JVM itself writes is not JSON: `Terminating due to java.lang.OutOfMemoryError: Java heap space` (exit code 3) and the thread dump after `SIGQUIT`. `LogShapeTest` pins the shape against the real `log4j2.xml`; decision: `docs/adr/0006-logs-from-stdout.md`.

**Metrics** are pushed over OTLP, there is no scrape endpoint (documented exception to the port-9090 rule: the Java service delivers its RED series over OTLP). `build_info{service,version,commit}` is a gauge with value 1. JVM runtime metrics (`opentelemetry-runtime-telemetry-java17`, JMX based): `jvm.memory.*`, `jvm.gc.*`, `jvm.thread.count`, `jvm.class.*`, `jvm.cpu.*` (Prometheus `jvm_memory_used_bytes` and the like).

**Profiling** is on only with `PYROSCOPE_ADDR`.

The Pyroscope agent extracts a native library into `/tmp` and loads it, so `/tmp` must be writable **and executable** (an `emptyDir` is; a `noexec` tmpfs is not).

## Running locally

Requirements: JDK 21, Docker, [`grpcurl`](https://github.com/fullstorydev/grpcurl).

```bash
# build + run
./gradlew installDist
build/install/hipstershop/bin/AdService

# or via Docker
docker build -t ad-service .
docker run --rm -p 9555:9555 \
  -e OTEL_EXPORTER_OTLP_ENDPOINT=http://host.docker.internal:4317 \
  -e PYROSCOPE_ADDR=http://host.docker.internal:4040 \
  ad-service

# unit tests (a separate call from installDist, see Known limitations)
./gradlew test
```

Dependencies are locked (`gradle.lockfile`, SEC-01): a resolution that differs from the lockfile fails the build. After changing a version in `build.gradle`, regenerate it with `./gradlew installDist dependencies --write-locks` (run `installDist` and `dependencies` in the same call, `test` in a separate one: see Known limitations) and commit the lockfile.

### Manual gRPC testing

Reflection is on, so `grpcurl` needs no proto (`-proto` also works). Without a local `grpcurl`, the `fullstorydev/grpcurl` image works against a running container:

```bash
docker run --rm --network container:<ad-service container> fullstorydev/grpcurl:v1.9.1 \
  -plaintext -d '{"context_keys": ["kitchen"]}' localhost:9555 hipstershop.AdService/GetAds
```

```bash
# click on an ad, then read the counters (zero counts are omitted from grpcurl's JSON)
grpcurl -plaintext -proto src/main/proto/ad.proto -d '{"ad_id": "men-1"}' \
  localhost:9555 hipstershop.AdService/RecordClick
grpcurl -plaintext -proto src/main/proto/ad.proto -d '{}' \
  localhost:9555 hipstershop.AdService/GetAdStats

# ads for search words (returns the keyword ad `search-dresses`)
grpcurl -plaintext -proto src/main/proto/ad.proto -d '{"context_keys": ["dress"]}' \
  localhost:9555 hipstershop.AdService/GetAds

# ads for a product's categories (returns the two `men` ads)
grpcurl -plaintext -proto src/main/proto/ad.proto \
  -d '{"context_keys": ["men", "footwear", "mens-shoes"]}' \
  localhost:9555 hipstershop.AdService/GetAds

# random ads
grpcurl -plaintext -proto src/main/proto/ad.proto -d '{}' \
  localhost:9555 hipstershop.AdService/GetAds

# health (the standard service, found through reflection)
grpcurl -plaintext -d '{}' localhost:9555 grpc.health.v1.Health/Check
```

## Develop

Requirements: JDK 21 (the host has Java 1.8, so run Gradle in the `eclipse-temurin:21-jdk-alpine` container), Docker for the image, Python 3.12 for the docs check. The commands below are the ones the shared pipeline (`platform-demo-workflows`, `service-ci-java`) runs, so a failure can be reproduced without pushing. `Running locally` has the run commands.

| Step | Command | Result on 2026-11-22 |
|---|---|---|
| Unit tests | `./gradlew cleanTest test --no-daemon` (in `eclipse-temurin:21-jdk-alpine` + `apk add libc6-compat`, `--memory 1500m`, run as the host user with a Gradle home outside the repository, as JDK 21 is not on the host) | run: BUILD SUCCESSFUL, 241 tests, 0 failures, 0 errors, 0 skipped |
| Build | `./gradlew build -x test --no-daemon` (a separate call; `installDist test` in one call fails, see Known limitations) | run: BUILD SUCCESSFUL |
| Lint | `./gradlew compileJava --warning-mode all` is the pipeline's compile; the pipeline also reports `javac -Xlint:all` (v3.8.0, report only), reproduce with an init script that adds `-Xlint:all` to every `JavaCompile` task | run on `compileJava` and `compileTestJava` with `--rerun-tasks`: 0 warnings (it was 6 in main and 8 in the tests before this bundle) |
| Coverage | not in the build or the pipeline; measured once with the JaCoCo plugin 0.8.13 added by a Gradle init script (nothing committed) | run: 83.6 % of the lines of the hand-written classes (498 of 596), 37.1 % including the generated protobuf classes |
| Image | `docker build --pull --platform linux/amd64 --build-arg SERVICE_VERSION=final-test --build-arg SERVICE_COMMIT=<sha> -t platform-demo/ad-service:local .` | run: built, 109 MB (`docker image inspect`), `USER 10001:10001`, exec-form HEALTHCHECK reports `healthy`, reflection and the three RPCs answer, `docker stop` ends it in 0.8 s with exit 143 and the log line `Shutting down AdService...` |
| Image scan | `trivy image --severity CRITICAL,HIGH --exit-code 1 platform-demo/ad-service:local` (Trivy 0.76.1) | run: exit 0, no CRITICAL or HIGH findings |
| Dependency scan | `trivy fs --scanners vuln --severity CRITICAL,HIGH --exit-code 1 .` (what the pipeline's Dependency scan does, reads `gradle.lockfile`) | run: exit 0, no CRITICAL or HIGH findings |
| Code scan | `semgrep scan --config p/java --config p/owasp-top-ten --error --metrics=off` (semgrep 1.180.0, as the pipeline) | run: 0 findings (100 rules, 50 files) |
| Secret scan | `pre-commit run --all-files` (`.pre-commit-config.yaml`, gitleaks) or `gitleaks git --redact` | run with the gitleaks binary of the pre-commit cache, full history: no leaks found |
| Workflow lint | `actionlint` | run on 2026-11-21 (actionlint 1.7.12), no findings; the workflow files changed since only in the pinned `uses:` lines (v3.8.0): not re-run |
| Docs | `mkdocs build --strict` (mkdocs 1.6.1 + mkdocs-techdocs-core 1.7.1, Python 3.12 venv) and the link check `python3 -I tools/check-md-links.py .` from `platform-demo-workflows` | run, both passed (19 relative links in 16 pages, 0 broken) |
| Whole shop | local compose stack with this image, `local/smoke.sh` three times in a row | run: SMOKE PASSED 3 times, 87 PASS each, including the ad steps on the product, department and search pages and the ad click redirects; afterwards the ad-service container was `healthy` with 0 restarts, 134 log lines of which 0 `error`/`fatal`/`warning`, 132 MiB |
| Telemetry export | the image next to a throwaway Alloy with a debug exporter, `OTEL_EXPORTER_OTLP_ENDPOINT` set | run: the image started next to a throwaway Alloy with a debug exporter (`OTEL_EXPORTER_OTLP_ENDPOINT` set, 2 s metric interval). Received: `ads_impressions_total{ad_id}` (men-1 and men-2 = 3 after 3 `GetAds` calls), `ads_clicks_total{ad_id=men-1}` = 1, `build_info{version,commit}`, `rpc_server_*`, 20 `jvm.*` metrics, spans and log records; 0 error lines in the service log |

Not run: a Kubernetes deployment, the real LGTM stack (Mimir, Tempo, Loki; only a debug receiver was used), Pyroscope profiles, arm64 (amd64 only by decision), `buf` locally (the pipeline's Proto check runs it; `ad.proto` is unchanged by this bundle), a Gradle dependency audit beyond Trivy.

Run on 2026-12-22 (branch `final/ad-service`, P1-09 log changes): `./gradlew cleanTest test` 264 tests, 0 failures, 0 errors, 0 skipped; `compileJava compileTestJava` with `-Xlint:all` 0 warnings; `./gradlew build -x test` BUILD SUCCESSFUL; image built with `--pull --no-cache`, `trivy image --severity CRITICAL,HIGH` exit 0; `mkdocs build --strict` passed and the link check found 28 relative links in 17 pages, 0 broken; `pre-commit run --all-files` (private key, large files, secrets) passed. With the image and `local/check-logs.py` (startup with traffic and a Pyroscope address that answers 422, collector unreachable, invalid `ADS_CONFIG`, uncaught exception, out of memory, `SIGQUIT`): every rule passed except `Terminating due to java.lang.OutOfMemoryError` and the thread dump, which the JVM writes (on `main` the same run also failed on `Picked up JAVA_TOOL_OPTIONS`, the Pyroscope lines, severity `fatal` and the search words). `OTEL_LOGS_EXPORTER=none` against a throwaway Alloy and Loki: 28 stdout lines, 0 records in Loki; without it 28 and 28. `-XX:+PrintFlagsFinal` in the image with no `JAVA_TOOL_OPTIONS`: `MaxRAMPercentage = 60.000000` and `ExitOnOutOfMemoryError = true` (command line). Not run: semgrep (not installed on this host), the compose shop smoke, a Kubernetes deployment.

## Project structure

```
├── src/main/
│   ├── java/hipstershop/
│   │   ├── AdService.java       # entrypoint: ad config load (exit 1 if invalid), telemetry bootstrap, gRPC server, shutdown hook
│   │   ├── AdServiceImpl.java   # GetAds, RecordClick, GetAdStats handlers (+ metrics recording)
│   │   ├── AdCatalog.java       # loads and validates the ad JSON; matching, rotation, random fallback
│   │   ├── AdConfigException.java
│   │   ├── AdStats.java         # thread-safe in-memory impression/click counters
│   │   ├── AdsMap.java          # static access to the bundled default catalog (tests, one-arg AdServiceImpl)
│   │   ├── Metrics.java         # rpc_server_*, ads_*_total and build_info OTel metrics
│   │   ├── Telemetry.java       # OTel SDK + Pyroscope init, env contract, bounded shutdown
│   │   ├── LogConfig.java       # LOG_LEVEL / service name / version for log4j2.xml, java.util.logging bridge
│   │   ├── PyroscopeLog.java    # the Pyroscope agent's own messages, handed to Log4j2
│   │   ├── OtlpEnv.java         # OTEL_EXPORTER_OTLP_* headers and TLS files
│   │   ├── HealthCheck.java     # the image HEALTHCHECK: asks the local server for grpc.health.v1 status
│   │   └── BuildInfo.java       # version (SERVICE_VERSION, manifest, dev) and commit
│   ├── proto/ad.proto           # service contract
│   └── resources/
│       ├── ads.json             # bundled default ad config
│       ├── log4j2.xml           # appenders, levels
│       └── LogShape.json        # the JSON log shape
├── build.gradle                 # gRPC 1.79, OTel 1.49, Pyroscope agent, pinned Netty, dependency locking
├── gradle.lockfile              # locked dependency versions (SEC-01)
├── settings.gradle
├── gradlew / gradle/
└── Dockerfile                   # JDK builder -> JRE runtime
```

## Known limitations

- **Counters are per process and in memory**: they reset on every restart and each replica counts on its own, so `GetAdStats` and `ads_*_total` only describe the replica that answered (the metrics are the way to aggregate across replicas). There is no persistence and no de-duplication of clicks.
- The rotation counter is also per process, and shared by all keys: with several different matching sets interleaving, the rotation of one set can skip positions. It is meant to vary the ads shown, not to guarantee an even share.
- `ADS_CONFIG` is read once at start; changing ads means restarting the process (mounting the file as a ConfigMap and restarting is enough, no new image).
- The keywords of the bundled ads are a copy of the catalog's category words; categories added to the catalog later fall back to random ads until they are added to the config.
- The callers (frontend, load generator) are changed in their own repositories; this repo only provides the server side. The proto change is additive, so old callers keep working.
- The `/?category=<id>` links only work once the frontend supports the `category` query parameter (not part of this repo).
- Ad copy promises nothing the shop does not do (owner decision 2026-11-13): no prices, discounts, free shipping/returns or gift wrap, because the shop has no such logic (shipping is a flat per-zone tariff shown in the cart). The copy only names product groups that exist in the catalog seed. `AdsMapTest.bundledCopy_makesNoOffers` fails if a price, percentage, "free", "off", "for 2" or "gift wrap" wording comes back.
 Each such line now carries the exception class and stack (about 1.5 KB instead of 0.3 KB); with `OTEL_LOGS_EXPORTER=none` the log exporter's share of them is gone.
- Two things the JVM writes are not JSON and cannot be changed from the application: `Terminating due to java.lang.OutOfMemoryError: Java heap space` (one line, exit code 3) and the multi-line thread dump after `SIGQUIT`. The node collector has to join them (`docs/adr/0006-logs-from-stdout.md`).
- Graceful shutdown: `server.shutdown()`, then up to 3 s for in-flight RPCs (then `shutdownNow()`), then up to 5 s to flush telemetry; `terminationGracePeriodSeconds` of 10-15 s is plenty.
- The Pyroscope agent is not stopped on SIGTERM, so the last seconds of CPU samples are dropped.
- Under plain Docker or Compose the image `HEALTHCHECK` starts a JVM every 10 s (about 1.2 to 1.7 s wall time and about 79 MB peak memory per run, measured 2026-11-22: `docs/operations.md`). Kubernetes uses its own gRPC probes and does not run it.
- Metrics are pushed over OTLP, there is no scrape endpoint (`docs/adr/0004-metrics-pushed-over-otlp.md`); logs have no `request_id` (gRPC backends identify a request by `trace_id`, decision 2026-11-14).
- `./gradlew installDist test` in ONE call fails with a Gradle implicit-dependency validation error on `build/tmp` (the `adService` start-script task writes into `build/tmp`, which `installDist` then copies whole; the same code is on `main`). Run `installDist` and `test` as separate calls, as the pipeline does. The `bin/` folder of the installed distribution (and of the image) therefore also holds the stray folders `jar/`, `compileJava/` and `.cache/`; they are harmless. Pointing the `adService` task at its own output directory would fix both, and is left out on purpose: the repository is frozen and the change would alter the build output (found 2026-11-22).
- No code coverage report in the shared pipeline for Java (TEST-06 is a SHOULD); measured once with JaCoCo through a Gradle init script, see Develop.
