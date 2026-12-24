---
title: Observability with Prometheus
summary: Export Metabase metrics in Prometheus format, with a walkthrough of running Metabase and Prometheus together locally.
redirect_from:
  - /docs/latest/installation-and-operation/observability-with-prometheus
---

# Observability with Prometheus

You can export metrics in [Prometheus](https://prometheus.io/) format from your Metabase.

## Running Metabase and Prometheus locally

To give you an idea of how Metabase and Prometheus would work in your production environment, we'll walk through how to set up Metabase and Prometheus locally.

## Start up Metabase with `MB_PROMETHEUS_SERVER_PORT`

Download the latest [Metabase JAR](https://www.metabase.com/start/oss), and run Metabase using an environment variable to specify the Prometheus server port:

```sh
MB_PROMETHEUS_SERVER_PORT=9191 java -jar metabase.jar
```

The `MB_PROMETHEUS_SERVER_PORT=9191` specifies which port (`9191`) Metabase will use to send data to Prometheus. To clarify the ports that will be involved here:

- Port `3000` is the port Metabase uses to serve the Metabase app. You can set another port with [`MB_JETTY_PORT`](../configuring-metabase/environment-variables.md#mb_jetty_port) (e.g., `MB_JETTY_PORT=3001`).
- Port `9191` (or whichever port you specified with the [`MB_PROMETHEUS_SERVER_PORT`](../configuring-metabase/environment-variables.md#mb_prometheus_server_port) environment variable) is the port Prometheus uses to scrape metrics from Metabase.
- Port `9090` is the port Prometheus uses to serve the Prometheus application.

When you start Metabase, the Metabase logs will tell you that Metabase is starting the `prometheus metrics collector` and `prometheus metrics web-server`.

```sh
(truncated logs)
2022-09-01 17:47:38,808 INFO metabase.util :: Database setup took 3.4 s
2022-09-01 17:47:38,826 INFO metabase.core :: Setting up prometheus metrics
2022-09-01 17:47:38,827 INFO metabase.prometheus :: Starting prometheus metrics collector
2022-09-01 17:47:38,839 INFO metabase.prometheus :: Starting prometheus metrics web-server on port 9,191
(truncated logs)
```

You can view your locally running Metabase at `http://localhost:3000`.

Metabase serves the metrics at `/metrics` on the Prometheus port, so you can check that the endpoint works with:

```sh
curl http://localhost:9191/metrics
```

The metrics server only answers `GET` requests on `/metrics` with metrics. Any other method on `/metrics` gets a `405` response.

## Download and configure Prometheus

[Download Prometheus](https://prometheus.io/download/), and extract the files.

Change into the Prometheus directory, and add the following YAML file to configure your Prometheus:

## Prometheus configuration file example

```yaml
global:
  scrape_interval: 15s # By default, scrape targets every 15 seconds.

  # Attach these labels to any time series or alerts when communicating with
  # external systems (federation, remote storage, Alertmanager).
  external_labels:
    monitor: "codelab-monitor"

# A scrape configuration containing exactly one endpoint to scrape:
# Here it's Prometheus itself.
scrape_configs:
  # The job name is added as a label `job=<job_name>` to any timeseries scraped from this config.
  - job_name: "prometheus"

    # Override the global default and scrape targets from this job every 5 seconds.
    scrape_interval: 5s
    # use whatever port here that you set for MB_PROMETHEUS_SERVER_PORT
    static_configs:
      - targets: ["localhost:9191"]
```

You need to change the "target" to where Metabase is, for this particular example, Metabase resides in the same host where Prometheus is running ("localhost").

## Running Prometheus Locally

In a new terminal process in the Prometheus directory, run:

```sh
./prometheus --config.file=prometheus.yml
```

Then check `http://localhost:9090`. You should see the Prometheus app, and be able to search for various metrics emitted by Metabase.

![Prometheus page showing `jvm_thread_state` graph](https://cdn.metabase.com/docs/e4d1dfaf2e0553d6bb815f71f582d43fd1d74886888c190c65f118e516a8bb3a/prometheus.png)

## Sample metrics output

Here is some sample output from Metabase:

```
# HELP jvm_threads_current Current thread count of a JVM
# TYPE jvm_threads_current gauge
jvm_threads_current 81.0
# HELP jvm_threads_daemon Daemon thread count of a JVM
# TYPE jvm_threads_daemon gauge
jvm_threads_daemon 36.0
# HELP jvm_threads_peak Peak thread count of a JVM
# TYPE jvm_threads_peak gauge
jvm_threads_peak 81.0
# HELP jvm_threads_started_total Started thread count of a JVM
# TYPE jvm_threads_started_total counter
jvm_threads_started_total 104.0
# HELP jvm_threads_deadlocked Cycles of JVM-threads that are in deadlock waiting to acquire object monitors or ownable synchronizers
# TYPE jvm_threads_deadlocked gauge
jvm_threads_deadlocked 0.0
# HELP metabase_query_processor_query_total Did a query run by a specific driver succeed or fail
# TYPE metabase_query_processor_query_total counter
metabase_query_processor_query_total{driver="postgres",status="success",is_stats="false",} 42.0
# HELP c3p0_num_threads_awaiting_checkout_default_user C3P0 Number of threads awaiting checkout
# TYPE c3p0_num_threads_awaiting_checkout_default_user gauge
c3p0_num_threads_awaiting_checkout_default_user{database="metabase-postgres-app-db",} 0.0
```

## How to read Metabase metrics

Each metric family in the output starts with a `# HELP` line (the description) and a `# TYPE` line (the type), followed by one line per time series. Metabase exports four kinds of metrics:

- **Counters** only go up, and reset to zero when Metabase restarts. Their names end in `_total`. Use `rate()` or `increase()` to see how fast a counter grows.
- **Gauges** are values that can go up and down, like the number of busy connections or the current queue depth.
- **Histograms** record a distribution of observed values, such as durations. A histogram named `<name>` is exposed as `<name>_bucket` series (one per `le` bucket boundary), plus `<name>_count` and `<name>_sum`. Most Metabase histograms measure milliseconds and end in `_ms`. Use `histogram_quantile()` on the `_bucket` series to estimate percentiles.
- **Summaries** also record a distribution. Metabase exports one summary, `jvm_gc_collection_seconds`, as `_count` and `_sum` series.

Labels split a metric into multiple time series. For example, `metabase_query_processor_query_total` has `driver`, `status`, and `is_stats` labels, so you can separate successful and failed queries per database driver. Label names use underscores in the output (for example, the `job-name` label is exported as `job_name`).

A labeled metric only appears in the output after Metabase has recorded at least one value for a given combination of labels, unless Metabase initializes that combination at startup. If a metric from the tables below is missing from your output, it usually means the related feature hasn't run yet on that instance.

Some metrics are only recorded by features that are part of Metabase's paid plans, or by optional features like semantic search. Those metrics stay absent or at zero on instances that don't use the feature.

## Exported metrics

The tables below list the metrics Metabase can export. Descriptions come from Metabase's metric definitions. Metrics that belong to optional or paid features only show up when those features are in use.

### JVM and process

Metabase registers the standard JVM and process collectors from the Prometheus Java client. These metrics keep their standard names, without a `metabase_` prefix. The two `metabase_application_jvm_*` metrics are Metabase's own JVM measurements.

| Metric                                       | Type      | Labels  | Description                                                                                                                                |
| -------------------------------------------- | --------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------ |
| `jvm_gc_collection_seconds`                  | summary   | `gc`    | Time spent in a given JVM garbage collector, in seconds. Exposed as `jvm_gc_collection_seconds_count` and `jvm_gc_collection_seconds_sum`. |
| `jvm_memory_bytes_used`                      | gauge     | `area`  | Used bytes of a given JVM memory area (`heap` or `nonheap`).                                                                               |
| `jvm_memory_bytes_committed`                 | gauge     | `area`  | Committed bytes of a given JVM memory area.                                                                                                |
| `jvm_memory_bytes_max`                       | gauge     | `area`  | Maximum bytes of a given JVM memory area.                                                                                                  |
| `jvm_memory_bytes_init`                      | gauge     | `area`  | Initial bytes of a given JVM memory area.                                                                                                  |
| `jvm_memory_objects_pending_finalization`    | gauge     | none    | The number of objects waiting in the finalizer queue.                                                                                      |
| `jvm_memory_pool_bytes_used`                 | gauge     | `pool`  | Used bytes of a given JVM memory pool.                                                                                                     |
| `jvm_memory_pool_bytes_committed`            | gauge     | `pool`  | Committed bytes of a given JVM memory pool.                                                                                                |
| `jvm_memory_pool_bytes_max`                  | gauge     | `pool`  | Maximum bytes of a given JVM memory pool.                                                                                                  |
| `jvm_memory_pool_bytes_init`                 | gauge     | `pool`  | Initial bytes of a given JVM memory pool.                                                                                                  |
| `jvm_memory_pool_collection_used_bytes`      | gauge     | `pool`  | Used bytes after the last collection of a given JVM memory pool.                                                                           |
| `jvm_memory_pool_collection_committed_bytes` | gauge     | `pool`  | Committed bytes after the last collection of a given JVM memory pool.                                                                      |
| `jvm_memory_pool_collection_max_bytes`       | gauge     | `pool`  | Maximum bytes after the last collection of a given JVM memory pool.                                                                        |
| `jvm_memory_pool_collection_init_bytes`      | gauge     | `pool`  | Initial bytes after the last collection of a given JVM memory pool.                                                                        |
| `jvm_threads_current`                        | gauge     | none    | Current thread count of the JVM.                                                                                                           |
| `jvm_threads_daemon`                         | gauge     | none    | Daemon thread count of the JVM.                                                                                                            |
| `jvm_threads_peak`                           | gauge     | none    | Peak thread count of the JVM.                                                                                                              |
| `jvm_threads_started_total`                  | counter   | none    | Number of threads started by the JVM.                                                                                                      |
| `jvm_threads_deadlocked`                     | gauge     | none    | Number of threads deadlocked waiting for object monitors or ownable synchronizers.                                                         |
| `jvm_threads_deadlocked_monitor`             | gauge     | none    | Number of threads deadlocked waiting for object monitors.                                                                                  |
| `jvm_threads_state`                          | gauge     | `state` | Current count of threads by state.                                                                                                         |
| `process_cpu_seconds_total`                  | counter   | none    | Total user and system CPU time spent, in seconds.                                                                                          |
| `process_start_time_seconds`                 | gauge     | none    | Start time of the process, in seconds since the Unix epoch.                                                                                |
| `process_open_fds`                           | gauge     | none    | Number of open file descriptors.                                                                                                           |
| `process_max_fds`                            | gauge     | none    | Maximum number of open file descriptors.                                                                                                   |
| `process_virtual_memory_bytes`               | gauge     | none    | Virtual memory size, in bytes.                                                                                                             |
| `process_resident_memory_bytes`              | gauge     | none    | Resident memory size, in bytes.                                                                                                            |
| `metabase_application_jvm_hiccups`           | histogram | none    | Duration in milliseconds of system-induced pauses.                                                                                         |
| `metabase_application_jvm_allocation_rate`   | gauge     | none    | Heap allocation rate in bytes/sec.                                                                                                         |

### Jetty web server

These metrics describe requests handled by the Jetty web server that serves the Metabase application.

| Metric                                | Type    | Labels | Description                                                          |
| ------------------------------------- | ------- | ------ | -------------------------------------------------------------------- |
| `jetty_requests_total`                | counter | none   | Number of requests.                                                  |
| `jetty_requests_active`               | gauge   | none   | Number of requests currently active.                                 |
| `jetty_requests_max`                  | gauge   | none   | Maximum number of requests that have been active at once.            |
| `jetty_request_time_max_seconds`      | gauge   | none   | Maximum time spent executing a request.                              |
| `jetty_request_time_seconds_total`    | counter | none   | Total time spent executing requests.                                 |
| `jetty_dispatched_total`              | counter | none   | Number of requests handled.                                          |
| `jetty_dispatched_active`             | gauge   | none   | Number of active requests being handled.                             |
| `jetty_dispatched_active_max`         | gauge   | none   | Maximum number of active requests handled.                           |
| `jetty_dispatched_time_max`           | gauge   | none   | Maximum time spent dispatching a request.                            |
| `jetty_dispatched_time_seconds_total` | counter | none   | Total time spent handling requests.                                  |
| `jetty_async_requests_total`          | counter | none   | Total number of async requests.                                      |
| `jetty_async_requests_waiting`        | gauge   | none   | Currently waiting async requests.                                    |
| `jetty_async_requests_waiting_max`    | gauge   | none   | Maximum number of waiting async requests.                            |
| `jetty_async_dispatches_total`        | counter | none   | Number of requests that have been asynchronously dispatched.         |
| `jetty_expires_total`                 | counter | none   | Number of async requests that have expired.                          |
| `jetty_responses_total`               | counter | `code` | Total responses, grouped by status code class (`1xx` through `5xx`). |
| `jetty_responses_bytes_total`         | counter | none   | Total number of bytes across all responses.                          |

### Database connection pools (c3p0)

Metabase reads these gauges from its c3p0 connection pools at scrape time. The `database` label is the pool name. Pools include the application database, each connected warehouse, the Quartz scheduler pool, and semantic search pools.

| Metric                                            | Type  | Labels     | Description                                           |
| ------------------------------------------------- | ----- | ---------- | ----------------------------------------------------- |
| `c3p0_max_pool_size`                              | gauge | `database` | Maximum pool size.                                    |
| `c3p0_min_pool_size`                              | gauge | `database` | Minimum pool size.                                    |
| `c3p0_num_connections`                            | gauge | `database` | Number of connections in the pool.                    |
| `c3p0_num_idle_connections`                       | gauge | `database` | Number of idle connections in the pool.               |
| `c3p0_num_busy_connections`                       | gauge | `database` | Number of busy (checked out) connections in the pool. |
| `c3p0_num_threads_awaiting_checkout_default_user` | gauge | `database` | Number of threads waiting to check out a connection.  |

### Build and startup info

| Metric                                    | Type  | Labels                                            | Description                                                                                            |
| ----------------------------------------- | ----- | ------------------------------------------------- | ------------------------------------------------------------------------------------------------------ |
| `metabase_info_build`                     | gauge | `date`, `hash`, `major_version`, `tag`, `version` | Build information for this instance. The value is always 1, and the version details are in the labels. |
| `metabase_startup_jvm_to_complete_millis` | gauge | none                                              | Duration in milliseconds from JVM start to Metabase initialization complete.                           |
| `metabase_startup_init_duration_millis`   | gauge | none                                              | Duration in milliseconds of Metabase's initialization function.                                        |

### Query processor, results cache, and pivot tables

| Metric                                                  | Type      | Labels                         | Description                                                                                                |
| ------------------------------------------------------- | --------- | ------------------------------ | ---------------------------------------------------------------------------------------------------------- |
| `metabase_query_processor_metrics_adjust_total`         | counter   | none                           | Number of queries with metrics processed by the metrics adjust middleware.                                 |
| `metabase_query_processor_metrics_adjust_errors_total`  | counter   | none                           | Number of errors when processing metrics in the metrics adjust middleware.                                 |
| `metabase_query_processor_computed_weak_map_queries`    | gauge     | none                           | Number of queries cached in lib.computed/weak-map.                                                         |
| `metabase_query_processor_query_total`                  | counter   | `driver`, `is_stats`, `status` | Number of queries run, by driver, status (`success` or `failure`), and whether the query is a stats query. |
| `metabase_query_processor_cache_lookups_total`          | counter   | `outcome`                      | Results-cache lookups of cacheable queries, by outcome (fresh, stale, miss, ignored, canceled).            |
| `metabase_query_processor_cache_writes_total`           | counter   | `outcome`                      | Results-cache writes after a query ran, by outcome (stored, ineligible, not-stored).                       |
| `metabase_query_processor_cache_bytes_written_total`    | counter   | none                           | Serialized bytes of query results written to the results cache.                                            |
| `metabase_query_processor_pivot_queries_finished_total` | counter   | `outcome`, `path`              | Pivot queries that reached a terminal state, by path and outcome.                                          |
| `metabase_query_processor_pivot_query_duration_ms`      | histogram | `outcome`, `path`              | Duration in milliseconds of pivot queries, by path and outcome.                                            |
| `metabase_query_processor_pivot_setting_enabled`        | gauge     | none                           | Whether use-native-pivot-tables is enabled on this instance (0 or 1).                                      |

### Databases, connection types, and sync

| Metric                                       | Type      | Labels                                           | Description                                                                                                                                                                                              |
| -------------------------------------------- | --------- | ------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `metabase_database_status`                   | gauge     | `connection_type`, `driver`, `healthy`, `reason` | Number of database health checks, by driver, result, failure reason, and connection type. Metabase increments this gauge once per health check.                                                          |
| `metabase_app_db_cluster_lock_body_ms`       | histogram | none                                             | Duration in milliseconds that the body of a cluster lock ran. The lock can be held for longer, until an enclosing transaction ends. Each attempt of a retried body counts, and so does each nested lock. |
| `metabase_db_connection_write_op_total`      | counter   | `connection_type`                                | JDBC connection pool acquisitions by connection type (default, write-data, or admin).                                                                                                                    |
| `metabase_db_connection_type_resolved_total` | counter   | `connection_type`                                | Non-default connection details resolved by effective-details (driver-agnostic). Only incremented when an overlay (write-data or admin details) is genuinely used, not on fallback.                       |
| `metabase_sync_failures_total`               | counter   | `driver`                                         | Number of sync operation failures.                                                                                                                                                                       |
| `metabase_sync_step_query_rows_total`        | counter   | `driver`, `step`                                 | Number of rows that the warehouse queries of sync steps returned.                                                                                                                                        |
| `metabase_sync_step_query_duration_ms`       | histogram | `driver`, `step`                                 | Duration in milliseconds of each warehouse query of a sync step, to the end of its rows.                                                                                                                 |
| `metabase_sync_catalog_reads_total`          | counter   | `driver`, `read`                                 | Number of catalog reads (tables, fields, indexes, nested fields) that sync made.                                                                                                                         |
| `metabase_sync_catalog_read_ms_total`        | counter   | `driver`, `read`                                 | Total duration in milliseconds of the catalog reads that sync made.                                                                                                                                      |

### Search

| Metric                                              | Type      | Labels              | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| --------------------------------------------------- | --------- | ------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `metabase_search_index_reindexes_total`             | counter   | `model`             | Number of reindexed search entries.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `metabase_search_index_updates_total`               | counter   | `model`             | Number of updated search entries.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| `metabase_search_index_error_total`                 | counter   | none                | Number of errors encountered when indexing for search.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `metabase_search_appdb_index_batches_skipped_total` | counter   | `table_type`        | Number of search index batches skipped because the upsert errored.                                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `metabase_search_index_documents_skipped_total`     | counter   | `model`             | Number of individual search documents skipped because building the document errored.                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| `metabase_search_index_update_ms_total`             | counter   | none                | Total number of ms updating the index.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `metabase_search_index_update_duration_ms`          | histogram | none                | Duration in milliseconds that index update jobs took.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `metabase_search_index_reindex_ms_total`            | counter   | none                | Total number of ms reindexing the index.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `metabase_search_index_reindex_duration_ms`         | histogram | none                | Duration in milliseconds that index reindex jobs took.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    |
| `metabase_search_reindex_lease_events_total`        | counter   | `engine`, `event`   | Search reindex lease outcomes and failures by engine.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `metabase_search_reindex_lease_held_duration_ms`    | histogram | `engine`            | Duration in milliseconds that a search reindex lease was held.                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `metabase_search_appdb_index_size`                  | gauge     | none                | Estimated number of rows in this instance's active appdb search index table.                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `metabase_search_queue_size`                        | gauge     | none                | Number of updates on the search indexing queue.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `metabase_search_operation_duration_ms`             | histogram | `caller`            | Search duration in milliseconds, once per API search, Metabot search or ranked MCP search that reaches its handler, searches with no query text included; for MCP the timer covers the search and its collection paths, not the response built from them. Agent API searches are not counted. The caller is `api`, `metabot` or `mcp`. `metabase-search/operations` counts the same searches by outcome.                                                                                                                                  |
| `metabase_search_operations_total`                  | counter   | `caller`, `outcome` | Searches counted by `metabase-search/operation-duration-ms`, by caller and outcome. The outcome is `success`, `partial` (a Metabot search completed although some of its queries failed, for example by timing out waiting for a shared search permit, even if it found nothing), `rejected` (the handler threw a 4xx error) or `error`. A Metabot search where no query succeeds, and an MCP search where any query fails, take the outcome of the first failure, and a permit timeout is `error`.                                       |
| `metabase_search_rank_duration_ms`                  | histogram | `engine`            | Duration in milliseconds of successful rank stages, by engine (`appdb`, `in-place` or `semantic`), for nonblank API, Metabot and MCP queries. Includes engine execution and permission filtering, and on the semantic engine any keyword fallback. One Metabot or MCP search can execute several ranks in parallel.                                                                                                                                                                                                                       |
| `metabase_search_stage_ms_total`                    | counter   | `caller`, `stage`   | Total milliseconds spent in each search stage, by caller, failures and searches with no query text included. Every caller records `rank` and `page`; API searches add `model-set` when they count available models, and Metabot and MCP searches add `queue` (waiting for a shared search permit) and `enrich`. Stages do not nest, but Metabot and MCP searches queue and rank their queries on parallel workers, so their `queue` and `rank` totals are worker time and can exceed wall-clock time. Agent API searches are not counted. |
| `metabase_search_permit_attempts_total`             | counter   | `outcome`           | Attempts to take one of the search permits shared by Metabot, MCP and Agent API searches, by outcome: `acquired`, `timeout`, `interrupted` or `error`. API searches take no permit.                                                                                                                                                                                                                                                                                                                                                       |
| `metabase_search_permits_in_use`                    | gauge     | none                | Shared search permits held now. One Metabot or MCP search can hold all of them.                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `metabase_search_permits_waiting`                   | gauge     | none                | Search workers waiting now for a shared search permit, an estimate. One Metabot or MCP search runs up to one worker per permit.                                                                                                                                                                                                                                                                                                                                                                                                           |
| `metabase_search_response_ok_total`                 | counter   | none                | Number of successful search requests.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| `metabase_search_response_error_total`              | counter   | none                | Number of errors when responding to search requests.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
| `metabase_search_response_results`                  | histogram | none                | Distribution of the total number of results matched by an API search request, before pagination and capped at 1000.                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `metabase_search_engine_configuration_mismatch`     | gauge     | none                | Whether the configured search engine is unknown or unsupported.                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `metabase_search_engine_default`                    | gauge     | `engine`            | Whether a given engine is being used as the default. User can override via cookie.                                                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `metabase_search_engine_active`                     | gauge     | `engine`            | Whether a given engine is active. This does NOT mean that it is the default.                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `metabase_search_index_coverage_ratio`              | gauge     | `index`             | Fraction (0-1) of the items that should be indexed that actually are, per search index.                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `metabase_search_index_garbage_count`               | gauge     | `index`             | Absolute number of indexed items that should not be indexed (orphaned or no longer a candidate), per search index.                                                                                                                                                                                                                                                                                                                                                                                                                        |
| `metabase_search_index_staleness_seconds`           | gauge     | `index`             | Age in seconds of the oldest known-pending change not yet reflected in the index (indexer/reconcile backlog), per search index.                                                                                                                                                                                                                                                                                                                                                                                                           |

### Semantic search, pgvector, and entity retrieval

| Metric                                                      | Type      | Labels                  | Description                                                                                                                                                                                                                                          |
| ----------------------------------------------------------- | --------- | ----------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `metabase_pgvector_store_available`                         | gauge     | `storage`               | Whether the given pgvector storage is available to this instance.                                                                                                                                                                                    |
| `metabase_pgvector_store_connected`                         | gauge     | `storage`               | Whether the last connection probe to the given pgvector storage succeeded.                                                                                                                                                                           |
| `metabase_pgvector_store_last_success_timestamp_seconds`    | gauge     | `storage`               | Unix timestamp of the last successful probe to the given pgvector storage.                                                                                                                                                                           |
| `metabase_search_semantic_index_size`                       | gauge     | none                    | Number of rows in the active semantic index table.                                                                                                                                                                                                   |
| `metabase_search_semantic_dlq_size`                         | gauge     | none                    | Number of rows in the active semantic index dead-letter-queue table.                                                                                                                                                                                 |
| `metabase_search_semantic_gate_size`                        | gauge     | none                    | Number of rows in the semantic gate table.                                                                                                                                                                                                           |
| `metabase_search_semantic_embedding_tokens_total`           | counter   | `model`, `provider`     | Number of tokens consumed by the given embedding model and provider. Not all providers track token use.                                                                                                                                              |
| `metabase_search_semantic_token_tracking_failures_total`    | counter   | `model`                 | Number of embedding calls whose token-tracking row failed to save, so semantic_search_token_tracking undercounts their tokens.                                                                                                                       |
| `metabase_search_semantic_permission_filter_ms_total`       | counter   | none                    | Total number of ms spent filtering readable docs.                                                                                                                                                                                                    |
| `metabase_search_semantic_collection_filter_ms_total`       | counter   | none                    | Total number of ms spent filtering search results by collection.                                                                                                                                                                                     |
| `metabase_search_semantic_collection_id_filter_ms_total`    | counter   | none                    | Total number of ms spent filtering search results by collection id.                                                                                                                                                                                  |
| `metabase_search_semantic_search_ms_total`                  | counter   | `embedding_model`       | Total number of ms spent performing a semantic search.                                                                                                                                                                                               |
| `metabase_search_semantic_embedding_ms_total`               | counter   | `embedding_model`       | Total number of ms spent calculating the embedding of the search string.                                                                                                                                                                             |
| `metabase_search_semantic_db_query_ms_total`                | counter   | `embedding_model`       | Total number of ms spent querying the search index.                                                                                                                                                                                                  |
| `metabase_search_semantic_vector_inner_ms_total`            | counter   | `strategy`              | Total ms spent in the inner vector subquery (diagnostic, off by default).                                                                                                                                                                            |
| `metabase_search_semantic_vector_tuples_scanned_total`      | counter   | `strategy`              | Total tuples the vector scan visited, returned plus filter-removed (diagnostic, off by default).                                                                                                                                                     |
| `metabase_search_semantic_prefilter_pool_size_total`        | counter   | `strategy`              | Total rows a filter-first (brute-force) scan would have computed distances over (diagnostic, off by default).                                                                                                                                        |
| `metabase_search_semantic_vector_scan_used_index_total`     | counter   | `plan_node`, `strategy` | Count of vector searches by strategy and the plan node chosen for the index-table scan (diagnostic, off by default).                                                                                                                                 |
| `metabase_search_semantic_appdb_scores_ms_total`            | counter   | none                    | Total number of ms spent adding appdb-based scores.                                                                                                                                                                                                  |
| `metabase_search_semantic_fallback_triggered_total`         | counter   | `fallback_engine`       | Number of times semantic search triggered fallback to appdb search due to insufficient results.                                                                                                                                                      |
| `metabase_search_semantic_error_fallback_total`             | counter   | `fallback_engine`       | Number of times semantic search failed with an error and fell back to another engine.                                                                                                                                                                |
| `metabase_search_semantic_results_before_fallback`          | histogram | none                    | Distribution of result counts from semantic search when fallback is triggered.                                                                                                                                                                       |
| `metabase_search_semantic_fallback_results_usage`           | histogram | none                    | Distribution of count of fallback results used to supplement semantic search.                                                                                                                                                                        |
| `metabase_search_semantic_gate_write_ms`                    | histogram | none                    | Distribution of semantic search gate write latency.                                                                                                                                                                                                  |
| `metabase_search_semantic_gate_timeout_ms`                  | histogram | none                    | Distribution of caught semantic search gate timeout durations.                                                                                                                                                                                       |
| `metabase_search_semantic_gate_write_documents_total`       | counter   | none                    | Total number of gate documents issued to the semantic search gate table.                                                                                                                                                                             |
| `metabase_search_semantic_gate_write_modified_total`        | counter   | none                    | Total number of records modified in the gate table.                                                                                                                                                                                                  |
| `metabase_search_semantic_indexer_loop_ms_total`            | counter   | none                    | Total number of ms spent in the semantic search indexer loop.                                                                                                                                                                                        |
| `metabase_search_semantic_indexer_sleep_ms_total`           | counter   | none                    | Total number of ms the semantic indexer loop had control but was asleep.                                                                                                                                                                             |
| `metabase_search_semantic_indexer_poll_to_poll_interval_ms` | histogram | none                    | Distribution of time elapsed between semantic search indexer polls (pg clock).                                                                                                                                                                       |
| `metabase_search_semantic_indexer_read_gate_poll_ms_total`  | counter   | none                    | Total number of ms the semantic search indexer spent polling the gate.                                                                                                                                                                               |
| `metabase_search_semantic_indexer_read_documents_ms_total`  | counter   | none                    | Total number of ms the semantic search indexer spent looking up candidate document details.                                                                                                                                                          |
| `metabase_search_semantic_indexer_write_indexing_ms_total`  | counter   | none                    | Total number of ms the semantic search indexer spent actually indexing (includes embedding/hnsw indexing), NOTE 'normal' mode only.                                                                                                                  |
| `metabase_search_semantic_indexer_write_metadata_ms_total`  | counter   | none                    | Total number of ms the semantic indexer spent updating metadata (includes watermark/stall updates).                                                                                                                                                  |
| `metabase_search_semantic_indexer_stalled`                  | gauge     | none                    | Whether or not the semantic search indexer is stalled - 0 = normal, 1 = stall.                                                                                                                                                                       |
| `metabase_search_semantic_indexer_dlq_loop_ms_total`        | counter   | none                    | Total number of ms the semantic indexer spent in dead letter queue processing.                                                                                                                                                                       |
| `metabase_search_semantic_indexer_dlq_successes_total`      | counter   | none                    | Number of successful semantic search DLQ retries.                                                                                                                                                                                                    |
| `metabase_search_semantic_indexer_dlq_failures_total`       | counter   | none                    | Number of failed semantic search DLQ retries.                                                                                                                                                                                                        |
| `metabase_entity_retrieval_reconcile_duration_ms`           | histogram | `scope`                 | "Duration (ms) of a library entity index reconcile run, labelled :scope full.                                                                                                                                                                        |
| `metabase_entity_retrieval_docs_inserted_total`             | counter   | none                    | Number of documents embedded and inserted into the library entity index.                                                                                                                                                                             |
| `metabase_entity_retrieval_docs_deleted_total`              | counter   | none                    | Number of documents garbage-collected from the library entity index.                                                                                                                                                                                 |
| `metabase_entity_retrieval_search_failed_total`             | counter   | none                    | Number of library entity index searches that errored and returned no results (e.g. a dimension mismatch before the next reconcile heals it). The nlq profile has no in-profile fallback once the curated tool is offered, so this is a real failure. |
| `metabase_entity_retrieval_index_documents`                 | gauge     | none                    | Number of documents in the library entity index, as of the last full reconcile.                                                                                                                                                                      |
| `metabase_entity_retrieval_index_entities`                  | gauge     | none                    | Number of distinct entities in the library entity index, as of the last full reconcile.                                                                                                                                                              |

### Metabot and the Slack bot

| Metric                                                       | Type      | Labels                                      | Description                                                                                                                                                                                                                                                  |
| ------------------------------------------------------------ | --------- | ------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `metabase_slackbot_responses_generated_total`                | counter   | `result`, `source`                          | Number of responses generated by the Slack bot.                                                                                                                                                                                                              |
| `metabase_slackbot_response_duration_ms`                     | histogram | `source`                                    | Duration in milliseconds of Slack bot response generation.                                                                                                                                                                                                   |
| `metabase_slackbot_responses_deleted_total`                  | counter   | none                                        | Number of Slack bot responses deleted by users.                                                                                                                                                                                                              |
| `metabase_slackbot_file_uploads_total`                       | counter   | `result`                                    | Number of files attached to Slack bot messages, by what became of each.                                                                                                                                                                                      |
| `metabase_slackbot_responses_truncated_total`                | counter   | none                                        | Number of Slack bot responses truncated because they exceeded Slack's message limits.                                                                                                                                                                        |
| `metabase_slackbot_viz_links_dropped_total`                  | counter   | none                                        | Number of visualization query links dropped from Slack bot messages because the linked title exceeded Slack's block limits.                                                                                                                                  |
| `metabase_slackbot_responses_undeliverable_total`            | counter   | none                                        | Number of Slack bot responses that reached the user as nothing at all, because the plain-text fallback failed too.                                                                                                                                           |
| `metabase_metabot_llm_requests_total`                        | counter   | `model`, `provider`, `source`               | LLM provider API requests.                                                                                                                                                                                                                                   |
| `metabase_metabot_llm_retries_total`                         | counter   | `model`, `provider`, `source`               | LLM provider retry attempts.                                                                                                                                                                                                                                 |
| `metabase_metabot_llm_errors_total`                          | counter   | `error_type`, `model`, `provider`, `source` | LLM provider API errors (excluding retries).                                                                                                                                                                                                                 |
| `metabase_metabot_llm_duration_ms`                           | histogram | `model`, `provider`, `source`               | LLM request duration (ms).                                                                                                                                                                                                                                   |
| `metabase_metabot_llm_input_tokens_total`                    | counter   | `model`, `provider`, `source`               | LLM input tokens.                                                                                                                                                                                                                                            |
| `metabase_metabot_llm_output_tokens_total`                   | counter   | `model`, `provider`, `source`               | LLM output tokens.                                                                                                                                                                                                                                           |
| `metabase_metabot_llm_cache_creation_tokens_total`           | counter   | `model`, `provider`, `source`               | LLM cache creation input tokens (Anthropic prompt caching).                                                                                                                                                                                                  |
| `metabase_metabot_llm_cache_read_tokens_total`               | counter   | `model`, `provider`, `source`               | LLM cache read input tokens (Anthropic prompt caching).                                                                                                                                                                                                      |
| `metabase_metabot_llm_tokens_per_call`                       | histogram | `model`, `provider`, `source`               | Tokens per LLM call.                                                                                                                                                                                                                                         |
| `metabase_metabot_agent_requests_total`                      | counter   | `profile_id`                                | Agent loop invocations.                                                                                                                                                                                                                                      |
| `metabase_metabot_agent_errors_total`                        | counter   | `profile_id`                                | Agent loop errors.                                                                                                                                                                                                                                           |
| `metabase_metabot_agent_iterations`                          | histogram | `profile_id`                                | Iterations per agent run.                                                                                                                                                                                                                                    |
| `metabase_metabot_agent_duration_ms`                         | histogram | `profile_id`                                | Full agent loop duration (ms).                                                                                                                                                                                                                               |
| `metabase_metabot_message_persist_bytes`                     | histogram | `profile_id`                                | Size in bytes of persisted metabot message data (JSON).                                                                                                                                                                                                      |
| `metabase_metabot_turn_started_total`                        | counter   | `profile_id`                                | A metabot turn was started (user row + assistant placeholder inserted).                                                                                                                                                                                      |
| `metabase_metabot_custom_expression_generate_requests_total` | counter   | `mode`                                      | Custom expression generation requests.                                                                                                                                                                                                                       |
| `metabase_metabot_custom_expression_generate_errors_total`   | counter   | `mode`, `reason`                            | Custom expression generation requests that returned an error.                                                                                                                                                                                                |
| `metabase_metabot_used_tables_extraction_total`              | counter   | none                                        | Number of used-tables extractions attempted.                                                                                                                                                                                                                 |
| `metabase_metabot_used_tables_extraction_errors_total`       | counter   | none                                        | Number of used-tables extractions that threw an unhandled exception.                                                                                                                                                                                         |
| `metabase_metabot_used_tables_extraction_warnings_total`     | counter   | `reason`                                    | Number of used-table extraction failures caught and logged (may be >1 per invocation).                                                                                                                                                                       |
| `metabase_metabot_used_tables_extraction_dropped_total`      | counter   | none                                        | Number of used-tables extraction tasks dropped because the background executor's queue was full.                                                                                                                                                             |
| `metabase_metabot_used_tables_extraction_timeouts_total`     | counter   | none                                        | Number of used-tables extractions abandoned because they exceeded the extraction timeout.                                                                                                                                                                    |
| `metabase_metabot_used_tables_extraction_duration_ms`        | histogram | none                                        | Duration in milliseconds of used-tables extraction.                                                                                                                                                                                                          |
| `metabase_metabot_tool_executor_pool_size`                   | gauge     | none                                        | Size of the metabot tool executor pool: the most tool calls that run at once.                                                                                                                                                                                |
| `metabase_metabot_tool_executor_active`                      | gauge     | none                                        | Metabot tool calls running now.                                                                                                                                                                                                                              |
| `metabase_metabot_tool_executor_queued`                      | gauge     | none                                        | Metabot tool calls waiting for a free tool executor thread.                                                                                                                                                                                                  |
| `metabase_metabot_tool_executor_wait_ms`                     | histogram | none                                        | Time in milliseconds a metabot tool call waits for a free tool executor thread, from reaching the pool to start. Excludes the wait on earlier calls.                                                                                                         |
| `metabase_metabot_sql_reference_checks_total`                | counter   | `status`                                    | Reference checks of Metabot SQL, by outcome: `ran`, `skipped` (no table check ran: the caller turned it off, the dialect has none, a table tag, or SQL that does not compile; the card and snippet check can still have run), or `failed` (the check threw). |

### Notifications and email

| Metric                                              | Type      | Labels                          | Description                                                                                                                  |
| --------------------------------------------------- | --------- | ------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- |
| `metabase_email_messages_total`                     | counter   | none                            | Number of emails sent.                                                                                                       |
| `metabase_email_message_errors_total`               | counter   | none                            | Number of errors when sending emails.                                                                                        |
| `metabase_notification_send_ok_total`               | counter   | `payload_type`                  | Number of successful notification sends.                                                                                     |
| `metabase_notification_send_error_total`            | counter   | `payload_type`                  | Number of errors when sending notifications.                                                                                 |
| `metabase_notification_temp_storage_total`          | counter   | `storage`                       | Number and type of temporary storage uses.                                                                                   |
| `metabase_notification_wait_duration_ms`            | histogram | `payload_type`                  | Duration in milliseconds that notifications wait in the processing queue before being picked up for delivery.                |
| `metabase_notification_send_duration_ms`            | histogram | `payload_type`                  | Duration in milliseconds spent actively sending/delivering the notification after being picked up from the queue.            |
| `metabase_notification_total_duration_ms`           | histogram | `payload_type`                  | Total duration in milliseconds from when notification was queued until delivery completion (sum of wait and send durations). |
| `metabase_notification_channel_send_ok_total`       | counter   | `channel_type`, `payload_type`  | Number of successful channel sends.                                                                                          |
| `metabase_notification_channel_send_error_total`    | counter   | `channel_type`, `payload_type`  | Number of errors when sending channel notifications.                                                                         |
| `metabase_notification_concurrent_tasks`            | gauge     | none                            | Number of concurrent notification sends.                                                                                     |
| `metabase_notification_template_render_total`       | counter   | `channel_type`, `template_type` | Number of notification template render attempts.                                                                             |
| `metabase_notification_template_create_total`       | counter   | `channel_type`                  | Number of notification templates created.                                                                                    |
| `metabase_notification_template_update_total`       | counter   | `channel_type`                  | Number of notification templates updated.                                                                                    |
| `metabase_notification_image_buffer_pooled_total`   | counter   | none                            | Number of chart rasterization images backed by a pooled buffer.                                                              |
| `metabase_notification_image_buffer_unpooled_total` | counter   | none                            | Number of chart rasterization images too large for the pool, allocated fresh.                                                |

### Transforms

| Metric                                             | Type      | Labels                              | Description                                                                                        |
| -------------------------------------------------- | --------- | ----------------------------------- | -------------------------------------------------------------------------------------------------- |
| `metabase_transforms_job_runs_total`               | counter   | `run_method`                        | Total number of transform job runs started.                                                        |
| `metabase_transforms_job_runs_completed_total`     | counter   | `run_method`                        | Number of transform job runs that completed successfully.                                          |
| `metabase_transforms_job_runs_failed_total`        | counter   | `run_method`                        | Number of transform job runs that failed.                                                          |
| `metabase_transforms_job_run_duration_ms`          | histogram | `run_method`                        | Duration in milliseconds of transform job runs.                                                    |
| `metabase_transforms_stage_started_total`          | counter   | `stage_label`, `stage_type`         | Number of transform stages started.                                                                |
| `metabase_transforms_stage_completed_total`        | counter   | `stage_label`, `stage_type`         | Number of transform stages completed successfully.                                                 |
| `metabase_transforms_stage_failed_total`           | counter   | `stage_label`, `stage_type`         | Number of transform stages that failed.                                                            |
| `metabase_transforms_stage_duration_ms`            | histogram | `stage_label`, `stage_type`         | Duration in milliseconds of individual transform stages.                                           |
| `metabase_transforms_data_transfer_bytes`          | histogram | `stage_label`                       | Size in bytes of data transferred during transform stages.                                         |
| `metabase_transforms_data_transfer_rows`           | histogram | `stage_label`                       | Number of rows transferred during transform stages.                                                |
| `metabase_transforms_cancelation_requests_total`   | counter   | `status`                            | Number of transform run cancelation requests issued, labeled by status (ok, error).                |
| `metabase_transforms_cancelation_completed_total`  | counter   | `outcome`                           | Number of transform run cancelations that completed, labeled by outcome (success, timeout, error). |
| `metabase_transforms_cancelation_latency_ms`       | histogram | `outcome`                           | Duration in milliseconds from a cancelation request to its completion, labeled by outcome.         |
| `metabase_transforms_incremental_rows`             | histogram | `full_incremental_run`, `type`      | Source-available vs. target-processed row counts for incremental transform runs.                   |
| `metabase_transforms_python_api_call_duration_ms`  | histogram | none                                | Duration of Python runner API calls.                                                               |
| `metabase_transforms_python_api_calls_total`       | counter   | `status`                            | Total number of Python runner API calls.                                                           |
| `metabase_transforms_timeouts_total`               | counter   | `type`                              | Number of transform runs and job runs marked timed out (per-run timeout handler or sweeper).       |
| `metabase_transforms_timeout_detection_latency_ms` | histogram | `type`                              | Time in ms between a transform run/job exceeding its timeout and the sweeper detecting it.         |
| `metabase_transforms_inspector_discovery_total`    | counter   | `status`                            | Transform Inspector lens discovery calls.                                                          |
| `metabase_transforms_inspector_lens_total`         | counter   | `complexity`, `lens_type`, `status` | Transform Inspector lens retrievals.                                                               |
| `metabase_transforms_inspector_query_duration_ms`  | histogram | `lens_type`, `status`               | Duration in ms of Transform Inspector lens query execution.                                        |

### Message queue

| Metric                                     | Type      | Labels                            | Description                                                 |
| ------------------------------------------ | --------- | --------------------------------- | ----------------------------------------------------------- |
| `metabase_mq_queue_depth`                  | gauge     | `backend`, `channel`, `status`    | Batch count per queue by status, across all queue backends. |
| `metabase_mq_queue_poll_results_total`     | counter   | `backend`, `result`               | Queue poll results by outcome, across all queue backends.   |
| `metabase_mq_batch_stale_recoveries_total` | counter   | `backend`, `channel`, `transport` | Batches recovered from stale processing state.              |
| `metabase_mq_batches_handled_total`        | counter   | `channel`, `status`, `transport`  | Batches handled by status.                                  |
| `metabase_mq_dedup_messages_dropped_total` | counter   | `channel`                         | Messages dropped by dedup before publishing.                |
| `metabase_mq_handle_duration_ms`           | histogram | `channel`, `transport`            | Duration in milliseconds to process a batch.                |
| `metabase_mq_messages_published_total`     | counter   | `channel`, `transport`            | Total messages published.                                   |
| `metabase_mq_publish_buffer_depth`         | gauge     | `channel`                         | Messages sitting in the publish buffer awaiting flush.      |
| `metabase_mq_messages_received_total`      | counter   | `channel`, `transport`            | Individual messages delivered to handlers.                  |
| `metabase_mq_batches_retried_total`        | counter   | `channel`, `reason`               | Queue batches that will be re-attempted, by `reason`.       |
| `metabase_mq_batches_dropped_total`        | counter   | `channel`, `reason`               | Queue batches permanently dropped by `reason`.              |

### Background tasks (Quartz)

| Metric                                       | Type    | Labels               | Description                                                                |
| -------------------------------------------- | ------- | -------------------- | -------------------------------------------------------------------------- |
| `metabase_tasks_quartz_tasks_executed_total` | counter | `job_name`, `status` | How many tasks this metabase instance has executed by job-name and status. |
| `metabase_tasks_quartz_tasks_states`         | gauge   | `state`              | How many tasks are in a given state in the entire quartz cluster.          |

### Embedding and the SDK

| Metric                                              | Type    | Labels   | Description                                                    |
| --------------------------------------------------- | ------- | -------- | -------------------------------------------------------------- |
| `metabase_sdk_response_total`                       | counter | `status` | Number of SDK embedding responses by status code.              |
| `metabase_embedding_iframe_response_total`          | counter | `status` | Number of iframe embedding responses by status code.           |
| `metabase_embedding_iframe_full_app_response_total` | counter | `status` | Number of full-app iframe embedding responses by status code.  |
| `metabase_embedding_iframe_static_response_total`   | counter | `status` | Number of static iframe embedding responses by status code.    |
| `metabase_embedding_public_response_total`          | counter | `status` | Number of public embedding responses by status code.           |
| `metabase_embedding_simple_response_total`          | counter | `status` | Number of simple (modular) embedding responses by status code. |

### SQL parsing and SQL tools

| Metric                                                 | Type      | Labels                         | Description                                                                |
| ------------------------------------------------------ | --------- | ------------------------------ | -------------------------------------------------------------------------- |
| `metabase_sql_parsing_context_timeouts_total`          | counter   | none                           | Number of Python/GraalVM SQL parsing execution timeouts.                   |
| `metabase_sql_parsing_sqlglot_java_timeouts_total`     | counter   | none                           | Number of SQL parsing calls to the Java port of sqlglot that timed out.    |
| `metabase_sql_parsing_context_acquisitions_total`      | counter   | none                           | Number of Python contexts acquired from the pool.                          |
| `metabase_sql_parsing_context_creations_total`         | counter   | none                           | Number of new Python contexts created.                                     |
| `metabase_sql_parsing_context_disposals_expired_total` | counter   | none                           | Number of Python contexts disposed, after idling or a timeout.             |
| `metabase_sql_parsing_shadow_comparisons_total`        | counter   | `dialect`, `method`, `outcome` | Comparisons of the primary and shadow SQL parsers, by outcome.             |
| `metabase_sql_parsing_shadow_duration_ms`              | histogram | `method`, `parser`             | Duration in milliseconds of each parser's call in a shadow comparison.     |
| `metabase_sql_parsing_shadow_in_flight`                | gauge     | `parser`                       | Shadow SQL parser comparisons running or waiting to run, by shadow parser. |
| `metabase_sql_tools_operations_total`                  | counter   | `operation`, `parser`          | Total number of sql-tools operations started.                              |
| `metabase_sql_tools_operations_completed_total`        | counter   | `operation`, `parser`          | Number of sql-tools operations completed successfully.                     |
| `metabase_sql_tools_operations_failed_total`           | counter   | `operation`, `parser`          | Number of sql-tools operations that threw an exception.                    |
| `metabase_sql_tools_operation_duration_ms`             | histogram | `operation`, `parser`          | Duration in milliseconds of sql-tools operations.                          |

### API, frontend, and exports

| Metric                                             | Type    | Labels   | Description                                                                                                              |
| -------------------------------------------------- | ------- | -------- | ------------------------------------------------------------------------------------------------------------------------ |
| `metabase_csv_upload_failed_total`                 | counter | none     | Number of failures when uploading CSV.                                                                                   |
| `metabase_api_unhandled_errors_total`              | counter | none     | Number of unhandled API errors (500s without explicit status code).                                                      |
| `metabase_frontend_errors_total`                   | counter | `type`   | Number of frontend errors reported by the browser.                                                                       |
| `metabase_frontend_analytics_events_dropped_total` | counter | none     | Number of frontend analytics events dropped before being POSTed to the backend, because the client-side buffer was full. |
| `metabase_export_errors_total`                     | counter | `format` | Number of errors during data export.                                                                                     |

### Remote sync

| Metric                                             | Type      | Labels                | Description                                             |
| -------------------------------------------------- | --------- | --------------------- | ------------------------------------------------------- |
| `metabase_remote_sync_export_duration_ms`          | histogram | none                  | Duration in milliseconds that remote-sync exports took. |
| `metabase_remote_sync_exports_total`               | counter   | none                  | Number of remote-sync export calls.                     |
| `metabase_remote_sync_exports_failed_total`        | counter   | none                  | Number of failed remote-sync export calls.              |
| `metabase_remote_sync_import_duration_ms`          | histogram | none                  | Duration in milliseconds that remote-sync imports took. |
| `metabase_remote_sync_imports_total`               | counter   | none                  | Number of remote-sync import calls.                     |
| `metabase_remote_sync_imports_failed_total`        | counter   | none                  | Number of failed remote-sync import calls.              |
| `metabase_remote_sync_git_operations_total`        | counter   | `operation`, `remote` | Number of git operations.                               |
| `metabase_remote_sync_git_operations_failed_total` | counter   | `operation`, `remote` | Number of failed git operations.                        |

### Google Sheets

| Metric                                              | Type    | Labels   | Description                                                                      |
| --------------------------------------------------- | ------- | -------- | -------------------------------------------------------------------------------- |
| `metabase_gsheets_connection_creation_began_total`  | counter | none     | How many times the instance has initiated a Google Sheets connection creation.   |
| `metabase_gsheets_connection_creation_error_total`  | counter | `reason` | How many failures there were when creating a Google Sheets connection.           |
| `metabase_gsheets_connection_deleted_total`         | counter | none     | How many times the instance has deleted their Google Sheets connection.          |
| `metabase_gsheets_connection_manually_synced_total` | counter | none     | How many times the instance has manually sync'ed their Google Sheets connection. |

### Security Center and SCIM

| Metric                                                              | Type    | Labels                           | Description                                                                                           |
| ------------------------------------------------------------------- | ------- | -------------------------------- | ----------------------------------------------------------------------------------------------------- |
| `metabase_scim_response_ok_total`                                   | counter | none                             | Number of successful responses from SCIM endpoints.                                                   |
| `metabase_scim_response_error_total`                                | counter | none                             | Number of error responses from SCIM endpoints.                                                        |
| `metabase_security_center_last_sync_timestamp_seconds`              | gauge   | none                             | Unix timestamp (seconds since epoch) of the last successful Security Center.                          |
| `metabase_security_center_vulnerable_advisories`                    | gauge   | `acknowledged`, `severity`       | Number of advisories where this Metabase instance is potentially affected.                            |
| `metabase_security_center_health_checks`                            | gauge   | `check_id`, `severity`, `status` | 1 when the Security Center health check last had this status, else 0.                                 |
| `metabase_security_center_health_checks_last_run_timestamp_seconds` | gauge   | none                             | Unix timestamp (seconds since epoch) of the last background run of the Security Center health checks. |

### Content diagnostics, explorations, and data complexity

| Metric                                                  | Type      | Labels             | Description                                                                                                                                                     |
| ------------------------------------------------------- | --------- | ------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `metabase_data_complexity_scoring_duration_ms`          | histogram | none               | Duration (ms) of a full Data Complexity Score run end-to-end (enumerate + score for all three catalogs + Snowplow publish).                                     |
| `metabase_data_complexity_phase_duration_ms`            | histogram | `catalog`, `stage` | Duration (ms) of one stage (`enumerate` = DB fetch, `score` = in-memory scoring, `publish` = Snowplow emit) for one catalog within a Data Complexity Score run. |
| `metabase_content_diagnostics_scan_duration_ms_total`   | counter   | `status`           | Total milliseconds spent running Content Diagnostics scans, by outcome; over scan-runs it gives the mean scan.                                                  |
| `metabase_content_diagnostics_scan_runs_total`          | counter   | `stage`, `status`  | Number of Content Diagnostics scans, by outcome and, on failure, the stage that was running (none = succeeded, unknown = threw outside any stage).              |
| `metabase_content_diagnostics_scan_stage_ms_total`      | counter   | `stage`            | Total milliseconds Content Diagnostics scans spent in each stage (checker.<name>, enrich, insert, invalidate); bumped on stage success only.                    |
| `metabase_content_diagnostics_findings_persisted_total` | counter   | `finding_type`     | Number of findings persisted by a Content Diagnostics scan that completed its insert stage, by finding type.                                                    |
| `metabase_explorations_pending_queue_depth`             | gauge     | none               | Number of exploration_query rows currently in 'pending' status (awaiting execution by the explorations background runner).                                      |
| `metabase_explorations_oldest_pending_age_seconds`      | gauge     | none               | Age in seconds of the oldest still-pending exploration_query (0 when the queue is empty).                                                                       |
| `metabase_explorations_queries_processed_total`         | counter   | `status`           | Exploration queries processed.                                                                                                                                  |

### Usage analytics pipeline

| Metric                                    | Type    | Labels            | Description                                                                       |
| ----------------------------------------- | ------- | ----------------- | --------------------------------------------------------------------------------- |
| `metabase_metaplow_errors_total`          | counter | `stage`           | Metaplow event pipeline errors by stage.                                          |
| `metabase_metaplow_events_sent_total`     | counter | none              | Total Metaplow events successfully delivered to the collector.                    |
| `metabase_metaplow_queue_depth`           | gauge   | none              | Number of Metaplow events currently waiting in the send queue.                    |
| `metabase_metaplow_active_workers`        | gauge   | none              | Number of Metaplow events currently being sent.                                   |
| `metabase_analytics_relay_rejected_total` | counter | `reason`, `relay` | Public telemetry relay requests rejected without forwarding, by relay and reason. |

### Other product metrics

| Metric                                         | Type    | Labels       | Description                                                                                      |
| ---------------------------------------------- | ------- | ------------ | ------------------------------------------------------------------------------------------------ |
| `metabase_bug_report_legacy_reporter_total`    | counter | none         | Number of Slack bug reports whose reporter was sent as a name/email object instead of a boolean. |
| `metabase_geocoding_requests_total`            | counter | none         | Number of successful IP geocoding requests via GeoJS.                                            |
| `metabase_geocoding_errors_total`              | counter | none         | Number of errors when geocoding IP addresses via GeoJS.                                          |
| `metabase_card_unique_cards_failed_conversion` | gauge   | none         | Number of distinct cards which have :dataset_query {}, meaning MBQL 4 to 5 conversion failed.    |
| `metabase_token_check_attempt_total`           | counter | `status`     | Total number of token checks. Includes a status label.                                           |
| `experiment_runs_total`                        | counter | `experiment` | Number of experiment candidate runs.                                                             |
| `experiment_matches_total`                     | counter | `experiment` | Number of experiment runs where control and candidate matched.                                   |
| `experiment_mismatches_total`                  | counter | `experiment` | Number of experiment runs where control and candidate differed.                                  |
| `experiment_errors_total`                      | counter | `experiment` | Number of experiment runs where the candidate threw.                                             |
| `experiment_control_duration_ms_total`         | counter | `experiment` | Cumulative duration in milliseconds of experiment control code path.                             |
| `experiment_candidate_duration_ms_total`       | counter | `experiment` | Cumulative duration in milliseconds of experiment candidate code path.                           |
| `experiment_candidate_error_duration_ms_total` | counter | `experiment` | Cumulative duration in milliseconds of experiment candidate code path when it threw.             |
| `metabase_memoize_cache_size`                  | gauge   | `cache`      | Number of entries currently held in a monitored in-memory memoization cache.                     |

### Metrics web server

The Prometheus client library also registers metrics about the small web server that serves `/metrics` itself. Requests to `/metrics` are answered before they reach this instrumentation, so these metrics only count other requests to the metrics port.

| Metric                         | Type      | Labels                                    | Description                                                                            |
| ------------------------------ | --------- | ----------------------------------------- | -------------------------------------------------------------------------------------- |
| `http_requests_total`          | counter   | `method`, `status`, `statusClass`, `path` | Number of HTTP requests processed by the metrics web server.                           |
| `http_request_latency_seconds` | histogram | `method`, `status`, `statusClass`, `path` | Response latency, in seconds, of HTTP requests processed by the metrics web server.    |
| `http_exceptions_total`        | counter   | `method`, `path`                          | Number of exceptions encountered while the metrics web server processed HTTP requests. |

## What to watch

These PromQL queries cover the signals that usually matter most when you monitor a Metabase instance. Adjust the time windows and thresholds to your workload.

**Is Metabase up?** Prometheus sets the `up` metric to `1` when the last scrape of a target succeeded, and `0` when it failed.

```promql
up
```

**JVM heap usage.** The ratio of used to maximum heap. Sustained values close to `1` mean the JVM is under memory pressure.

```promql
jvm_memory_bytes_used{area="heap"} / jvm_memory_bytes_max{area="heap"}
```

**Garbage collection time.** Seconds spent in garbage collection per second, by collector.

```promql
sum by (gc) (rate(jvm_gc_collection_seconds_sum[5m]))
```

**Connection pool saturation.** Threads waiting to check out a connection, per pool. The `database` label is the pool name, for example `metabase-postgres-app-db` for the application database. Any sustained value above zero means requests are queueing for a connection.

```promql
max by (database) (c3p0_num_threads_awaiting_checkout_default_user)
```

**Busy connections compared to pool size.**

```promql
c3p0_num_busy_connections / c3p0_max_pool_size
```

**HTTP requests in flight, and server errors.** `jetty_responses_total` groups responses by `code` (`1xx` through `5xx`).

```promql
jetty_requests_active
```

```promql
sum(rate(jetty_responses_total{code="5xx"}[5m]))
```

**Average HTTP request time.**

```promql
rate(jetty_request_time_seconds_total[5m]) / rate(jetty_requests_total[5m])
```

**Query failure rate by driver.** The `status` label is `success` or `failure`.

```promql
sum by (driver) (rate(metabase_query_processor_query_total{status="failure"}[5m]))
/
sum by (driver) (rate(metabase_query_processor_query_total[5m]))
```

**Query throughput by driver.**

```promql
sum by (driver) (rate(metabase_query_processor_query_total[5m]))
```

**Results cache hit ratio.** Lookups with outcome `fresh` or `stale` were served from the results cache.

```promql
sum(rate(metabase_query_processor_cache_lookups_total{outcome=~"fresh|stale"}[15m]))
/
sum(rate(metabase_query_processor_cache_lookups_total[15m]))
```

**Database health check failures.** `metabase_database_status` counts health checks, labeled by `driver`, `healthy` (`true` or `false`), `reason`, and `connection_type`.

```promql
sum by (driver, reason) (increase(metabase_database_status{healthy="false"}[15m]))
```

**Failed background tasks.** The `status` label is `succeeded` or `failed`.

```promql
sum by (job_name) (increase(metabase_tasks_quartz_tasks_executed_total{status="failed"}[1h]))
```

**Stuck Quartz triggers.** Triggers in the `ERROR` or `BLOCKED` state across the Quartz cluster.

```promql
metabase_tasks_quartz_tasks_states{state=~"ERROR|BLOCKED"}
```

**Notification delivery errors and queue wait.**

```promql
sum by (payload_type) (rate(metabase_notification_send_error_total[15m]))
```

```promql
histogram_quantile(
  0.95,
  sum by (le, payload_type) (rate(metabase_notification_wait_duration_ms_bucket[15m]))
)
```

**Email errors.**

```promql
rate(metabase_email_message_errors_total[15m])
```

**Search latency.** The 95th percentile of search duration, in milliseconds, by caller (`api`, `metabot`, or `mcp`).

```promql
histogram_quantile(
  0.95,
  sum by (le, caller) (rate(metabase_search_operation_duration_ms_bucket[5m]))
)
```

**Sync failures by driver.**

```promql
sum by (driver) (increase(metabase_sync_failures_total[1h]))
```

## Grafana dashboards

You can graph these metrics in [Grafana](https://grafana.com/docs/grafana/latest/) with Prometheus as the data source.

A community-maintained dashboard built on Metabase's Prometheus metrics is available on GitHub at [yo-ga/grafana-metabase-dashboard](https://github.com/yo-ga/grafana-metabase-dashboard) and on Grafana at [dashboard 24133](https://grafana.com/grafana/dashboards/24133-metabase/). Review any community dashboard before you import it.

To get started, you can also import the starter dashboard below. In Grafana, go to **Dashboards** > **New** > **Import**, paste the JSON, and pick your Prometheus data source when prompted.

```json
{
  "title": "Metabase overview",
  "uid": "metabase-overview-starter",
  "tags": ["metabase", "prometheus"],
  "timezone": "browser",
  "schemaVersion": 38,
  "editable": true,
  "time": {
    "from": "now-6h",
    "to": "now"
  },
  "refresh": "1m",
  "__inputs": [
    {
      "name": "DS_PROMETHEUS",
      "label": "Prometheus",
      "description": "",
      "type": "datasource",
      "pluginId": "prometheus",
      "pluginName": "Prometheus"
    }
  ],
  "templating": {
    "list": [
      {
        "name": "job",
        "type": "query",
        "label": "Job",
        "datasource": {
          "type": "prometheus",
          "uid": "${DS_PROMETHEUS}"
        },
        "query": {
          "query": "label_values(jvm_threads_current, job)",
          "refId": "job"
        },
        "includeAll": true,
        "multi": false,
        "refresh": 2,
        "current": {}
      },
      {
        "name": "instance",
        "type": "query",
        "label": "Instance",
        "datasource": {
          "type": "prometheus",
          "uid": "${DS_PROMETHEUS}"
        },
        "query": {
          "query": "label_values(jvm_threads_current{job=\"$job\"}, instance)",
          "refId": "instance"
        },
        "includeAll": true,
        "multi": true,
        "refresh": 2,
        "current": {}
      }
    ]
  },
  "panels": [
    {
      "id": 1,
      "type": "stat",
      "title": "Metabase up",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 0
      },
      "targets": [
        {
          "refId": "A",
          "expr": "up{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "{{instance}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 2,
      "type": "timeseries",
      "title": "JVM heap used",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 0
      },
      "targets": [
        {
          "refId": "A",
          "expr": "jvm_memory_bytes_used{area=\"heap\",job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "used",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        },
        {
          "refId": "B",
          "expr": "jvm_memory_bytes_max{area=\"heap\",job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "max",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "bytes"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 3,
      "type": "timeseries",
      "title": "GC time per second",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 8
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (gc, instance) (rate(jvm_gc_collection_seconds_sum{job=\"$job\",instance=~\"$instance\"}[5m]))",
          "legendFormat": "{{instance}} {{gc}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "s"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 4,
      "type": "timeseries",
      "title": "Process CPU usage",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 8
      },
      "targets": [
        {
          "refId": "A",
          "expr": "rate(process_cpu_seconds_total{job=\"$job\",instance=~\"$instance\"}[5m])",
          "legendFormat": "{{instance}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "short"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 5,
      "type": "timeseries",
      "title": "HTTP requests active",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 16
      },
      "targets": [
        {
          "refId": "A",
          "expr": "jetty_requests_active{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "{{instance}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 6,
      "type": "timeseries",
      "title": "HTTP responses by status code",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 16
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (code) (rate(jetty_responses_total{job=\"$job\",instance=~\"$instance\"}[$__rate_interval]))",
          "legendFormat": "{{code}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "reqps"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 7,
      "type": "timeseries",
      "title": "Average HTTP request time",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 24
      },
      "targets": [
        {
          "refId": "A",
          "expr": "rate(jetty_request_time_seconds_total{job=\"$job\",instance=~\"$instance\"}[5m]) / rate(jetty_requests_total{job=\"$job\",instance=~\"$instance\"}[5m])",
          "legendFormat": "{{instance}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "s"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 8,
      "type": "timeseries",
      "title": "Connection pool: threads awaiting checkout",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 24
      },
      "targets": [
        {
          "refId": "A",
          "expr": "c3p0_num_threads_awaiting_checkout_default_user{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "{{instance}} {{database}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 9,
      "type": "timeseries",
      "title": "Connection pool: busy, idle, and max connections",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 32
      },
      "targets": [
        {
          "refId": "A",
          "expr": "c3p0_num_busy_connections{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "busy {{instance}} {{database}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        },
        {
          "refId": "B",
          "expr": "c3p0_num_idle_connections{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "idle {{instance}} {{database}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        },
        {
          "refId": "C",
          "expr": "c3p0_max_pool_size{job=\"$job\",instance=~\"$instance\"}",
          "legendFormat": "max {{instance}} {{database}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 10,
      "type": "timeseries",
      "title": "Query throughput by driver",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 32
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (driver) (rate(metabase_query_processor_query_total{job=\"$job\",instance=~\"$instance\"}[$__rate_interval]))",
          "legendFormat": "{{driver}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 11,
      "type": "timeseries",
      "title": "Query failure ratio by driver",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 40
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (driver) (rate(metabase_query_processor_query_total{status=\"failure\",job=\"$job\",instance=~\"$instance\"}[5m])) / sum by (driver) (rate(metabase_query_processor_query_total{job=\"$job\",instance=~\"$instance\"}[5m]))",
          "legendFormat": "{{driver}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "percentunit"
        },
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 12,
      "type": "timeseries",
      "title": "Results cache lookups by outcome",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 40
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (outcome) (rate(metabase_query_processor_cache_lookups_total{job=\"$job\",instance=~\"$instance\"}[$__rate_interval]))",
          "legendFormat": "{{outcome}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 13,
      "type": "timeseries",
      "title": "Database health check failures",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 48
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (driver, reason) (increase(metabase_database_status{healthy=\"false\",job=\"$job\",instance=~\"$instance\"}[15m]))",
          "legendFormat": "{{driver}} {{reason}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 14,
      "type": "timeseries",
      "title": "Failed background tasks",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 48
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (job_name) (increase(metabase_tasks_quartz_tasks_executed_total{status=\"failed\",job=\"$job\",instance=~\"$instance\"}[1h]))",
          "legendFormat": "{{job_name}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 15,
      "type": "timeseries",
      "title": "Notification sends and errors",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 0,
        "y": 56
      },
      "targets": [
        {
          "refId": "A",
          "expr": "sum by (payload_type) (rate(metabase_notification_send_ok_total{job=\"$job\",instance=~\"$instance\"}[$__rate_interval]))",
          "legendFormat": "ok {{payload_type}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        },
        {
          "refId": "B",
          "expr": "sum by (payload_type) (rate(metabase_notification_send_error_total{job=\"$job\",instance=~\"$instance\"}[$__rate_interval]))",
          "legendFormat": "error {{payload_type}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {},
        "overrides": []
      },
      "options": {}
    },
    {
      "id": 16,
      "type": "timeseries",
      "title": "Search duration p95 by caller",
      "datasource": {
        "type": "prometheus",
        "uid": "${DS_PROMETHEUS}"
      },
      "gridPos": {
        "h": 8,
        "w": 12,
        "x": 12,
        "y": 56
      },
      "targets": [
        {
          "refId": "A",
          "expr": "histogram_quantile(0.95, sum by (le, caller) (rate(metabase_search_operation_duration_ms_bucket{job=\"$job\",instance=~\"$instance\"}[5m])))",
          "legendFormat": "{{caller}}",
          "datasource": {
            "type": "prometheus",
            "uid": "${DS_PROMETHEUS}"
          }
        }
      ],
      "fieldConfig": {
        "defaults": {
          "unit": "ms"
        },
        "overrides": []
      },
      "options": {}
    }
  ]
}
```

## Further reading

- [Running Metabase](../troubleshooting-guide/running.md)
- [Profiling your Metabase](../troubleshooting-guide/profiling-metabase.md)
