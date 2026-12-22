---
id: troubleshoot-slow-dashboards
title: Slow dashboards and questions
description: Dashboards or questions take a long time to load, time out, got slower recently, or an embedded dashboard is slower than the same dashboard in Metabase.
tools: [read_logs]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- Call `read_logs` with level `warn` and the text `timeout`, and again with the text `Error processing query`. They only show queries that hit Metabase's query timeout or failed. Ordinary slowness isn't logged, so still ask the questions below.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Is it one dashboard, or everything?
2. Is it always slow, or only at certain times of day?
3. Is the same query slow when run directly in the database? If it is, the database is the bottleneck, not Metabase.
4. Is it only slow when embedded?

Causes to check, most common first:

One dashboard
- Too many cards on one dashboard or tab.
- Filters without default values, so cards load a lot of data.
- Heavy queries. Caching and models can help.
- Many people opening it at the same time.

Everything, or only at certain times
- The data warehouse is under load or undersized.
- The Metabase server is short on resources. On a self-hosted instance, `instance_status` shows the JVM memory and the processors.
- If `instance_status` shows the H2 application database, flag that H2 isn't meant for production.

Embedded only
- Read the section about embedded dashboards (the second docs page below) with `read_doc`, and check its causes.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/my-dashboard-is-slow.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/my-dashboard-is-slow.html#embedded-dashboard-is-slow-compared-to-original-dashboard
