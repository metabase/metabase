---
id: troubleshoot-sync-scan
title: Missing tables or columns (sync)
description: New tables, views or columns don't show up in Metabase, renamed or deleted columns still show their old state, or a question says that a relation or table does not exist.
tools: [database_status]
priority: 50
---
If the problem is filter dropdown values that are missing or out of date, say that this skill does not cover it. Call `filter_status` for the dashboard or the column, and work through it with the admin one cause at a time.

Ask one question at a time, and skip any the admin has already answered.

Check first:
- If you do not know which database it is, call `database_overview`. If more than one database could be the one they mean, ask which one.
- Call `database_status` for that database. It gives the initial sync status, the schema filter, and the newest sync and scan tasks with the error of each failed step.
- A `sync` row can say success while one of its steps failed: look at the failed tasks too.
- No failed tasks does not show that sync works. A scheduled sync that cannot connect writes no task at all, so call `check_database_connection` as well.
- If `database_status` or `database_overview` says that scheduled syncs are off, no scheduled sync runs, and that explains a sync that is old or missing, not a connection problem. Tell the admin to sync the database by hand, and ask whether the setting is on for a reason before they turn it off.
- `database_status` shows the schema filter as `*-filters-type` (inclusion or exclusion) and `*-filters-patterns` (comma-separated, `*` is a wildcard). If the filter leaves out the schema of the missing table, that is the cause.
- When a question fails, or says that a relation or table does not exist, call `question_status` for it. If you do not have its id, find it with `search`. `question_status` gives the error of each failed run, the source table of the question and whether that table is active in Metabase, and when the database last synced. For a question written in SQL, read its SQL with read_resource (`metabase://question/{id}`).
- A check can't tell whether it's missing for everyone or only some people, or whether it's new, so still ask those.

When the error says that a table or relation does not exist:
- On PostgreSQL and MySQL, when `check_database_connection` connects, the error means that the database has no table with that name now. A missing grant gives a different error: `permission denied for ...` on PostgreSQL, `SELECT command denied to user ...` on MySQL. So the table was renamed or dropped, and access of the database user is not the cause. For a question written in SQL, the SQL can also have the name wrong, for example in a different case.
- On other engines, one error can mean both. For example, SQL Server says `Invalid object name` and Snowflake says `does not exist or not authorized`, for a missing table and for a missing grant. There, keep access as a possible cause.
- First find the table that the error names. If it is not the source table that `question_status` shows, it is a joined table or a table in the SQL: read the question with read_resource, and do not use the state of the source table for it.
- If the table in the error is the source table, and `question_status` shows it active in Metabase, the table changed after the newest sync. Tell the admin to sync the database, and then to change the question to use the table's new name. After the sync, the new name shows in Metabase.
- If the table is not active in Metabase, a sync ran and did not find it. Look for its new name in the tables of the database with read_resource (`metabase://database/{id}/tables`), and tell the admin to change the question to use it.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Is it missing for everyone, or only for some people? If only some people, it's more likely permissions.
2. Is it one table or column, or a whole database or schema?
3. Is it new in the database, or was it in Metabase before? Was it renamed in the database?

Causes to check, most common first:
- Metabase hasn't synced since the change. A manual re-sync of the table or database is the first fix. A brand new database connection also needs time for its first sync.
- The schema is left out by the schema filter of the database (the `*-filters-*` details in `database_status`).
- The table was renamed or dropped in the database, and a question still uses the old name. After a sync, the question has to be fixed to use the new table.
- The database user Metabase connects with (the `user` in `database_status`) can't see the schema, table or view. Check it by querying the table from the SQL editor. On PostgreSQL and MySQL, this gives a `permission denied` or `command denied` error, not one that says the table does not exist.
- A job outside Metabase, such as a dbt or other ETL run, drops and recreates the table or view, and the grants of the database user Metabase connects with go with it. A failed sync step then says something like `permission denied for materialized view ...`, or the table goes inactive in Metabase. Ask whether a job rebuilds that object. The fix is on the database side: a default privilege for that user, or a grant in the job that recreates the object.
- The table is hidden in the table metadata. For a hidden column, call `filter_status` with the table id.
- The sync is failing. `database_status` lists the failed sync steps with their errors.
- Self-hosted with a community database driver: the driver may be out of date.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/sync-fingerprint-scan.html
- https://www.metabase.com/docs/latest/databases/sync-scan.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/cant-see-tables.html
