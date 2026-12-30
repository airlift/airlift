# OpenTelemetry

The OpenTelemetry metrics exporter converts objects exported through jmxutils into OpenTelemetry
`MetricData`. In normal Airlift applications, metrics are exposed by marking Java objects and
attributes as managed, exporting those objects through jmxutils, and letting the exporter derive
OpenTelemetry metric data from the exported type, managed attribute path, and export identity.

The exporter can also include raw platform MBeans when `metrics.jmx-object-names` is explicitly
configured. Those metrics do not have the same jmxutils export metadata, so they use a separate
best-effort conversion from `ObjectName`.

## Installing

Applications normally install the OpenTelemetry modules in Guice and configure the exporter to send
data to an OpenTelemetry collector:

```java
new Bootstrap(
        new OpenTelemetryModule("trino", nodeVersion),
        new OpenTelemetryExporterModule(),
        new OpenTelemetryMetricsModule(),
        ...);
```

`OpenTelemetryModule` creates the OpenTelemetry SDK objects and resource attributes.
`OpenTelemetryExporterModule` configures OTLP export for traces, metrics, and OpenTelemetry SDK log
records. Airlift application log export uses the same exporter configuration and factory code during
logging bootstrap, but it is enabled by `OpenTelemetryLoggingModule`.
`OpenTelemetryMetricsModule` adds the jmxutils managed-metrics producer to the
OpenTelemetry meter provider.

The default exporter protocol is gRPC and its default endpoint is `http://localhost:4317`. When
HTTP/protobuf is selected without an explicit endpoint, its default endpoint is
`http://localhost:4318`.
For OTLP HTTP/protobuf, configure the base collector URL and protocol:

```properties
otel.exporter.endpoint=http://otel-collector.example.com:4318
otel.exporter.protocol=http/protobuf
otel.exporter.interval=10s
```

For HTTP/protobuf, `otel.exporter.endpoint` is the base collector URL. Airlift derives the
signal-specific OTLP paths `/v1/traces`, `/v1/metrics`, and `/v1/logs`.

Collectors that require authentication or other request metadata can use `otel.exporter.headers`.
The same headers are sent for traces, metrics, and logs with either transport.

```properties
otel.exporter.headers=authorization=Bearer%20example-token,x-tenant=example
```

Separate `name=value` pairs with commas. A value may contain equals signs and literal plus signs.
Encode commas as `%2C` and percent signs as `%25`. Header names are case-insensitive and must be
unique. Airlift treats this property as sensitive and redacts it from configuration logs.

## Airlift Application Logs

To export ordinary Airlift/JUL application logs written through `io.airlift.log.Logger`, install an
`OpenTelemetryLoggingModule` as a top-level `Bootstrap` module. This lets Airlift start the OTLP
log handler during logging initialization, before the normal Guice injector has been created:

```java
OpenTelemetryLoggingModule otlpLogging =
        new OpenTelemetryLoggingModule("trino", nodeVersion);

new Bootstrap(
        otlpLogging,
        ...)
        .initialize();
```

Applications that also use Airlift's OpenTelemetry SDK should install `OpenTelemetryModule`; its
SDK logger provider binding uses the provider created during logging initialization.
`OpenTelemetryExporterModule` is not required for the Airlift application log handler itself. Add it
for the normal Guice-created OTLP span and metric exporter bindings, and for SDK log export when the
early Airlift application log handler is not enabled.

Enable the bridge explicitly:

```properties
node.id=trino-coordinator-1
log.otlp.enabled=true
```

`node.id` must be configured when OTLP application log export is enabled, so early logging uses a
stable `service.instance.id`. With the default gRPC exporter settings, this sends logs to
`http://localhost:4317`. For HTTP/protobuf:

```properties
node.id=trino-coordinator-1
log.otlp.enabled=true
otel.exporter.endpoint=http://localhost:4318
otel.exporter.protocol=http/protobuf
otel.exporter.log.max-queue-size=2048
otel.exporter.log.max-export-batch-size=512
otel.exporter.log.export-timeout=30s
```

The recommended production topology is application to local OpenTelemetry Collector over OTLP,
then collector to the logging backend. This replaces the older pattern of `log.path=tcp://...`
plus a collector `tcplog` receiver. The OTLP handler submits log records to the OpenTelemetry SDK
batch processor, which handles asynchronous bounded export, batching, and exporter timeouts. When
`OpenTelemetryModule` is also installed with `log.otlp.enabled=true`, the Guice-created SDK logger
provider binding uses the provider created by `OpenTelemetryLoggingModule`, so Airlift does not
create a second SDK logger provider for application logs. Additional `LogRecordProcessor` bindings
begin receiving records after Guice initialization; records emitted before then are not replayed.
Logs written before Airlift logging is configured remain on the early console path and are not
replayed.

## Span Filter

`otel.tracing.span-filter.drop` drops spans before they are created. It takes a comma-separated
list of `[scope-glob=>]name-glob[;children=reparent|drop]` rules:

```properties
otel.tracing.span-filter.drop=trino=>process, trino.catalog.*=>listTables;children=drop
```

- The scope is the instrumentation scope of the tracer. For the `Tracer` that `OpenTelemetryModule`
  binds, the scope is the service name. A rule without a scope applies to every tracer.
- The name is the name that the span is created with. HTTP server spans are created with the raw
  request URI, for example `GET /v1/task/q1/results/0`. The JAX-RS filter later renames them to
  the route, so a route name copied from a trace UI does not match.
- `*` is the only wildcard and matches any sequence of characters. Matching is case-sensitive and
  applies to the whole string.
- The first matching rule wins.
- With `children=reparent` (the default), the children of a dropped span attach to the parent of
  the dropped span. If the dropped span has no valid parent, the whole trace is dropped.
- With `children=drop`, the dropped span and all of its children are not sampled. Context
  propagated from the dropped subtree also carries an unsampled `traceparent`.

## Native OpenTelemetry Stats

Applications that use OpenTelemetry as their primary metrics path should usually configure the stats
backend before any stats objects are created:

```text
-Dio.airlift.stats.backend=opentelemetry
```

This may also be set from `main` before creating the Airlift bootstrap:

```java
System.setProperty("io.airlift.stats.backend", "opentelemetry");
```

The default Airlift stats backend keeps the traditional Airlift distribution state, including decay
windows for `TimeStat` and `DistributionStat`. When those values are exported to OpenTelemetry,
they are converted to summary metrics containing count, sum, and exported percentiles.

The OpenTelemetry stats backend records distribution values directly into OpenTelemetry-compatible
exponential histograms. The exporter emits those values as OpenTelemetry exponential histogram
metrics instead of summaries. In this mode, `TimeStat` and `DistributionStat` export one native
histogram at the metric name itself; the Airlift backend exports separate summary metrics such as
`.OneMinute`, `.FiveMinutes`, `.FifteenMinutes`, and `.AllTime`.

Example for a managed `TimeStat` attribute named `Time`:

```text
metric name: io.trino.sql.planner.optimizations.PlanOptimizer.Time
metric type: exponential histogram
unit: ns
```

## Metric Temporality

The `otel.exporter.metrics.temporality-preference` property selects the SDK temporality preference for both OTLP transports.
Temporality describes whether a point contains measurements for an interval or a cumulative total.
The default is `DELTA`.

| Preference   | SDK counters | SDK observable counters | SDK and native histograms | SDK up/down counters |
| ------------ | ------------ | ----------------------- | ------------------------- | -------------------- |
| `DELTA`      | Delta        | Delta                   | Delta                     | Cumulative           |
| `CUMULATIVE` | Cumulative   | Cumulative              | Cumulative                | Cumulative           |
| `LOWMEMORY`  | Delta        | Cumulative              | Delta                     | Cumulative           |

Both synchronous and observable up/down counters remain cumulative in every mode.
Native `CounterStat` values bypass SDK aggregation and remain cumulative in every mode.
The `LOWMEMORY` preference changes SDK observable counters, but uses the same native histogram conversion as `DELTA`.

To export cumulative metrics directly or convert them in an OpenTelemetry Collector, set:

```properties
otel.exporter.metrics.temporality-preference=CUMULATIVE
```

Cumulative mode bypasses native histogram conversion and allocates no conversion history.
A Collector that converts cumulative metrics needs enough memory for its history and consistent routing of each series to the same instance.

## Histogram Intervals

Native statistics retain cumulative histograms.
When the exporter requests delta histograms, each exporter converts these snapshots independently and retains its own bounded history.
Source timestamps identify creation and reset, including resets that refill the same buckets.
The following behavior and history limits apply to native histograms in both `DELTA` and `LOWMEMORY` modes.

The converter follows the OpenTelemetry Collector's `auto` policy for an unknown series.
It exports the first snapshot when the source start timestamp is at least the exporter start timestamp.
If the source starts earlier, or its start and observation timestamps match, the converter retains the snapshot without exporting it.
Later snapshots produce differences from the retained snapshot.

History survives collection gaps and expires after the configured `otel.exporter.histogram.max-staleness` without an observation.
The default is one hour.
In `DELTA` and `LOWMEMORY`, max staleness must exceed `otel.exporter.interval`.
Leave headroom above the export interval for delayed or missed collections.
Otherwise, expiry can suppress older sources indefinitely or repeatedly export cumulative totals as deltas.
`CUMULATIVE` does not require this constraint because it allocates no conversion history.

Expiry occurs during the next export, and shutdown clears all history.
After expiry, the first-snapshot policy applies again and can resend totals from sources that started after the exporter.
Failed exports do not restore previous history or replay an interval.

The following properties control history limits:

| Property                                                | Default  | Minimum |
| ------------------------------------------------------- | -------- | ------- |
| `otel.exporter.histogram.max-tracked-series`            | `100000` | `1`     |
| `otel.exporter.histogram.max-tracked-series-per-metric` | `2000`   | `1`     |
| `otel.exporter.histogram.max-staleness`                 | `1h`     | `1s`    |

A metric family combines resource, instrumentation scope, metric name, and unit.
When either series limit is reached, the converter drops new series until retained entries expire.
Size both limits for active series and recently disappeared series whose history has not expired.
For example, replacing every identity in a full metric family excludes all replacements until the old history expires.
With the default staleness, this delay can reach one hour.
An aggregate warning reports these drops at most once per minute.

The cumulative counter `opentelemetry_metrics_exporter_dropped_points` counts each input point rejected by a history or bucket limit once.
After the first drop, the exporter includes this counter in every export, including collections without histograms.
Warnings and failed exports do not reset its total.
The counter uses the application resource and the existing Airlift instrumentation scope.

Its only point attributes are `otel.component.type` and `otel.component.name`.
The type is `airlift_histogram_delta_exporter`, and the SDK assigns a distinct component name to each exporter.
The counter retains no labels from metric names, series attributes, or endpoints.
The existing `opentelemetry_metrics_dropped_points` counter continues to measure only producer-side losses.

Admitted series continue to export, and each histogram uses at most 160 buckets per sign after downscaling.
Downscaling merges adjacent buckets and preserves counts at lower precision.
If either bucket range still exceeds 160 buckets at minimum scale, the converter drops that point and continues exporting.
The rejection leaves any previous valid baseline and its expiry unchanged.
These drops also contribute to the aggregate warning and exporter drop counter.

The converter preserves SDK data reuse and owns the bucket arrays that it retains.
The global limit bounds additional conversion history across metric families, not total application memory.
Custom producers and changing series identities can consume history independently of native histogram allocation.
The converter uses the existing reader concurrency guard, transport timeout, and retry policy.

## jmxutils Managed Exports

Managed exports are objects exported through jmxutils `MBeanExporter`. For these metrics, jmxutils
provides both the original export inputs and the final `ObjectName` after the configured
`ObjectNameGenerator` runs.

The OpenTelemetry exporter uses this information as follows:

* The metric name starts with the full exported Java type name.
* The managed attribute path is appended to the metric name with dots. Flattened managed attributes
  omit the flattened getter's Java bean property name, but still include the child attribute names.
  Non-flattened nested attributes include each Java bean property name in the path.
* The final `ObjectName` key properties become OpenTelemetry attributes.
* `type=<simple type name>` is removed from the attributes because the exported type is already
  represented in the metric name.
* A default unqualified `name=<simple type name>` is removed for the same reason.
* An explicit generated name is kept as an attribute because it identifies the exported instance.
* Properties added by an `ObjectNameGenerator`, such as a Trino connector catalog, are kept as
  attributes because they identify the exported instance.

The attribute rule starts from the final `ObjectName` after the configured `ObjectNameGenerator`
runs. The exporter removes only object-kind properties already represented by the metric name, such
as the default `type` or unqualified `name`. All remaining properties are kept as OpenTelemetry
attributes, including properties added by an `ObjectNameGenerator`.

### Default Export

Export:

```java
newExporter(binder).export(NodeInfo.class).withGeneratedName();
```

Export metadata:

```text
exported type: io.airlift.node.NodeInfo
final ObjectName: io.airlift.node:name=NodeInfo
managed attribute path: Environment
```

OpenTelemetry output:

```text
metric name: io.airlift.node.NodeInfo.Environment
attributes: {}
```

The final `name=NodeInfo` property is not emitted as an attribute because it is the default object
kind name.

### Qualified Export

Export:

```java
newExporter(binder)
        .export(HttpClient.class)
        .annotatedWith(ForDiscoveryClient.class)
        .withGeneratedName();
```

Export metadata:

```text
exported type: io.airlift.http.client.HttpClient
final ObjectName: io.airlift.http.client:type=HttpClient,name=ForDiscoveryClient
managed attribute path: AllResponse
```

OpenTelemetry output:

```text
metric name: io.airlift.http.client.HttpClient.AllResponse
attributes:
  name = ForDiscoveryClient
```

The final `type=HttpClient` property is not emitted as an attribute because it is the object kind.
The `name=ForDiscoveryClient` property is emitted because it identifies the qualified binding. In
this example, the managed getter is `getStats()` with `@Flatten`, so the `Stats` property name is not
included in the metric name.

### Nested Attribute Path

For a non-flattened nested managed getter, the Java bean property name is included in the managed
attribute path.

Managed object:

```java
class Server
{
    @Managed
    @Nested
    public ThreadPoolStats getThreadPool()
    {
        return threadPool;
    }
}

class ThreadPoolStats
{
    @Managed
    public int getQueuedRequests()
    {
        return queuedRequests;
    }
}
```

Export metadata:

```text
exported type: io.airlift.http.server.Server
managed attribute path: ThreadPool.QueuedRequests
```

OpenTelemetry output:

```text
metric name: io.airlift.http.server.Server.ThreadPool.QueuedRequests
```

### Property Map Export

Export:

```java
exporter.exportWithGeneratedName(
        optimizerStats,
        PlanOptimizer.class,
        Map.of(
                "name", PlanOptimizer.class.getSimpleName(),
                "optimizer", "PredicatePushDown"));
```

Export metadata:

```text
exported type: io.trino.sql.planner.optimizations.PlanOptimizer
final ObjectName: trino.sql.planner:name=PlanOptimizer,optimizer=PredicatePushDown
original properties: name=PlanOptimizer, optimizer=PredicatePushDown
managed attribute path: Time
```

OpenTelemetry output:

```text
metric name: io.trino.sql.planner.optimizations.PlanOptimizer.Time
attributes:
  optimizer = PredicatePushDown
```

The final `name=PlanOptimizer` property is not emitted as an attribute because the original
properties used it as the object kind name.

### Generator-Added Identity

Trino connector object name generators add catalog identity to the final `ObjectName`.

Export metadata:

```text
exported type: io.trino.plugin.hive.HiveSplitManager
final ObjectName: trino.plugin.hive:type=HiveSplitManager,name=hive,catalog=hive
managed attribute path: QueuedSplits
```

OpenTelemetry output:

```text
metric name: io.trino.plugin.hive.HiveSplitManager.QueuedSplits
attributes:
  catalog = hive
  name = hive
```

The generated `catalog` property is preserved because it distinguishes one connector instance from
another.

## Configured JMX Metrics

Metrics collected from `metrics.jmx-object-names` are read directly from the platform MBean server.
They may not have jmxutils export metadata, so the exporter falls back to the final `ObjectName`:

* If the object name has a `type` property, that is used as the metric base and removed from
  attributes.
* Otherwise, if the object name has a `name` property, that is used as the metric base and removed
  from attributes.
* Otherwise, the object name domain is used as the metric base and all key properties are kept as
  attributes.

Example:

```text
final ObjectName: trino.execution.scheduler:segment=foo
managed attribute path: PlacementFailures
```

OpenTelemetry output:

```text
metric name: trino.execution.scheduler.PlacementFailures
attributes:
  segment = foo
```
