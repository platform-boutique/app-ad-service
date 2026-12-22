# Architecture

## Context

```mermaid
flowchart LR
    fe[frontend] -- "GetAds (100 ms deadline), RecordClick :9555" --> ad[ad-service]
    ad --> cfg[(ads.json or ADS_CONFIG)]
    ad -. "OTLP gRPC, optional" .-> otel[OTLP collector]
    ad -. "push, optional" .-> pyro[Pyroscope]
```

ad-service calls no other service. The ads come from a JSON config (the bundled `ads.json`, or the file named by `ADS_CONFIG`), read once at start. The impression and click counters live in memory, per process. The calls `GetAds` and `RecordClick` from the frontend were checked in its `origin/main` code on 2026-11-21 (`cmd/server/rpc.go`, `cmd/server/ads.go`); `GetAdStats` has no caller in the frontend.

## Request path

```mermaid
sequenceDiagram
    participant FE as frontend
    participant AD as ad-service
    FE->>AD: GetAds(context_keys)
    Note over AD: match keys against the configured ads, rotate, up to 2; none matched: 2 different random ads
    AD-->>FE: ads (each counts one impression)
    FE->>AD: RecordClick(ad id)
    AD-->>FE: counted, or NOT_FOUND for an unknown id
```

The matching rules and the config schema are in the README. The counters are exported as `ads_impressions_total{ad_id}` and `ads_clicks_total{ad_id}` over OTLP next to the `rpc_server_*` metrics.

## Components

| File | Role |
|---|---|
| `src/main/java/hipstershop/AdService.java` | entry point: loads the ad config (exit 1 if invalid), telemetry bootstrap, gRPC server with health and reflection, shutdown hook |
| `AdServiceImpl.java`, `AdCatalog.java`, `AdsMap.java`, `AdConfigException.java` | the handlers, loading and validating the config, matching and rotation, the bundled default catalog |
| `AdStats.java` | thread-safe in-memory impression and click counters |
| `Metrics.java`, `Telemetry.java`, `OtlpEnv.java`, `LogConfig.java`, `BuildInfo.java` | OTel metrics (`rpc_server_*`, `ads_*_total`, `build_info`), the SDK and Pyroscope setup with bounded shutdown, OTLP environment, log level and version |
| `HealthCheck.java` | the `healthcheck` entry point of the image `HEALTHCHECK` (exits 0 only on `SERVING`) |
| `src/main/proto/ad.proto` | the service contract (package `hipstershop`, additive changes only) |

## Decisions

1. [Ads from a JSON config, counters in memory](adr/0001-ads-from-config-with-in-memory-counters.md)
2. [The proto package stays `hipstershop`](adr/0002-proto-package-stays-hipstershop.md)
3. [The image HEALTHCHECK starts a short JVM in exec form](adr/0003-healthcheck-runs-a-jvm-in-exec-form.md)
4. [Metrics are pushed over OTLP](adr/0004-metrics-pushed-over-otlp.md)
5. [Server reflection registers v1 and v1alpha](adr/0005-reflection-v1-and-v1alpha.md)
6. [Logs are read from stdout; the OTLP log push can be switched off](adr/0006-logs-from-stdout.md)
