---
title: Timeouts
summary: The timeouts you can change in Metabase, from query and database connection limits to sessions, sync, transforms, AI, and the web server, with their defaults and environment variables.
---

# Timeouts

Metabase stops waiting for things that take too long, like a query, a database connection, or an LDAP server. You can change each timeout below with an environment variable on self-hosted Metabases. You can also set the inactivity timeout for [sessions](#sessions) in Admin settings. The variable names link to their entries on the [environment variables](./environment-variables.md) page, which has the details.

If a query hangs or times out and you're not sure where, check out [Troubleshooting connection timeouts](../troubleshooting-guide/timeout.md). Your load balancer, reverse proxy, or database can have timeouts of their own. Metabase Cloud has its own [query time limit](../cloud/limitations.md#queries-time-out-after-20-minutes).

## Queries and database connections

| Timeout                                                               | Default                                       | Environment variable                                                                                                                                  |
| --------------------------------------------------------------------- | --------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------- |
| Query run time                                                        | 20 minutes                                    | [`MB_DB_QUERY_TIMEOUT_MINUTES`](./environment-variables.md#mb_db_query_timeout_minutes)                                                               |
| Connecting to a database, like when you test a connection             | 10 seconds                                    | [`MB_DB_CONNECTION_TIMEOUT_MS`](./environment-variables.md#mb_db_connection_timeout_ms)                                                               |
| Waiting for a database response on an open connection                 | 30 minutes                                    | [`MB_JDBC_NETWORK_TIMEOUT_MS`](./environment-variables.md#mb_jdbc_network_timeout_ms)                                                                 |
| Waiting for a free connection when every connection is in use         | None: queries wait until a connection is free | [`MB_JDBC_DATA_WAREHOUSE_CONNECTION_POOL_CHECKOUT_TIMEOUT_MS`](./environment-variables.md#mb_jdbc_data_warehouse_connection_pool_checkout_timeout_ms) |
| Waiting after a query is canceled before interrupting its thread      | None: Metabase doesn't interrupt the thread   | [`MB_THREAD_INTERRUPT_ESCALATION_TIMEOUT_MS`](./environment-variables.md#mb_thread_interrupt_escalation_timeout_ms)                                   |
| Reclaiming an application database connection that was never returned | 1 hour                                        | [`MB_APPLICATION_DB_UNRETURNED_CONNECTION_TIMEOUT_SECONDS`](./environment-variables.md#mb_application_db_unreturned_connection_timeout_seconds)       |

The query run time and database connection timeouts apply both to your application database and to the databases you connect to Metabase. Queries in [transforms](#transforms) use the transform timeout instead of the query timeout.

If you raise the query timeout above 25 minutes, the default wait for a database response grows with it, to 5 minutes longer than the query timeout.

When the wait for a free connection has a limit and runs out, the query fails with a "service unavailable" (HTTP 503) error.

## Sessions

| Timeout                                             | Default                                 | Environment variable                                                  |
| --------------------------------------------------- | --------------------------------------- | --------------------------------------------------------------------- |
| Session length from login                           | 20160 minutes (two weeks)               | [`MAX_SESSION_AGE`](./environment-variables.md#max_session_age)       |
| Inactivity before logout (Pro and Enterprise plans) | None: sessions don't end for inactivity | [`MB_SESSION_TIMEOUT`](./environment-variables.md#mb_session_timeout) |

To set these up, see [Session expiration](../people-and-groups/changing-session-expiration.md).

## Authentication

| Timeout                                                                 | Default    | Environment variable                                                            |
| ----------------------------------------------------------------------- | ---------- | ------------------------------------------------------------------------------- |
| Waiting for the LDAP server before falling back to local authentication | 15 seconds | [`MB_LDAP_TIMEOUT_SECONDS`](./environment-variables.md#mb_ldap_timeout_seconds) |

## Sync

| Timeout                                                                        | Default    | Environment variable                                                                                        |
| ------------------------------------------------------------------------------ | ---------- | ----------------------------------------------------------------------------------------------------------- |
| A driver call during the fingerprint step of [sync](../databases/sync-scan.md) | 60 seconds | [`MB_FINGERPRINT_DRIVER_TIMEOUT_SECONDS`](./environment-variables.md#mb_fingerprint_driver_timeout_seconds) |

When a fingerprint call runs out of time, sync goes on without its answer, and skips that call for the rest of the database's tables in that run.

## Transforms

| Timeout                                | Default                  | Environment variable                                                      |
| -------------------------------------- | ------------------------ | ------------------------------------------------------------------------- |
| A transform run, including its queries | 240 minutes (four hours) | [`MB_TRANSFORM_TIMEOUT`](./environment-variables.md#mb_transform_timeout) |

On self-hosted Pro and Enterprise plans, you can change the transform timeout. On other Metabases, transforms always use the default.

## Git integration

| Timeout                                                              | Default    | Environment variable                                                                    |
| -------------------------------------------------------------------- | ---------- | --------------------------------------------------------------------------------------- |
| Waiting for the Git repository to respond (Pro and Enterprise plans) | 60 seconds | [`MB_GIT_SYNC_TIMEOUT_SECONDS`](./environment-variables.md#mb_git_sync_timeout_seconds) |

## AI and Metabot

| Timeout                                                         | Default     | Environment variable                                                                                        |
| --------------------------------------------------------------- | ----------- | ----------------------------------------------------------------------------------------------------------- |
| One Metabot chat turn                                           | 30 minutes  | [`MB_METABOT_CHAT_TURN_ASYNC_TIMEOUT_MS`](./environment-variables.md#mb_metabot_chat_turn_async_timeout_ms) |
| Connecting to an LLM provider                                   | 10 seconds  | [`MB_LLM_CONNECTION_TIMEOUT_MS`](./environment-variables.md#mb_llm_connection_timeout_ms)                   |
| Waiting for the next part of an LLM response                    | 120 seconds | [`MB_LLM_REQUEST_TIMEOUT_MS`](./environment-variables.md#mb_llm_request_timeout_ms)                         |
| Waiting for the next part of a response from your Ollama server | 5 minutes   | [`MB_LLM_OLLAMA_REQUEST_TIMEOUT_MS`](./environment-variables.md#mb_llm_ollama_request_timeout_ms)           |
| Waiting for the next part of a response from your vLLM server   | 5 minutes   | [`MB_LLM_VLLM_REQUEST_TIMEOUT_MS`](./environment-variables.md#mb_llm_vllm_request_timeout_ms)               |

When your Ollama or vLLM server generates a response, Metabase waits for it with that server's timeout in place of the timeout for the next part of an LLM response.

A Metabot chat turn uses the Metabot timeout in place of the web server's timeout for [streamed responses](#web-server-and-shutdown).

## Web server and shutdown

| Timeout                                                                        | Default    | Environment variable                                                                                              |
| ------------------------------------------------------------------------------ | ---------- | ----------------------------------------------------------------------------------------------------------------- |
| A response that the web server streams, like a CSV download                    | 10 minutes | [`MB_JETTY_ASYNC_RESPONSE_TIMEOUT`](./environment-variables.md#mb_jetty_async_response_timeout)                   |
| Waiting for open connections to close at shutdown                              | 5 seconds  | [`MB_JETTY_STOP_TIMEOUT`](./environment-variables.md#mb_jetty_stop_timeout)                                       |
| Waiting for queued and running notifications, like alerts, to send at shutdown | 20 seconds | [`MB_NOTIFICATION_SHUTDOWN_TIMEOUT_SECONDS`](./environment-variables.md#mb_notification_shutdown_timeout_seconds) |
