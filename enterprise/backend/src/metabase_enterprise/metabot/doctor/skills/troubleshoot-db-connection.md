---
id: troubleshoot-db-connection
title: Database connection failures
description: Metabase can't connect to a database, a connection that used to work stopped working, or questions fail with connection errors or "connections cannot be acquired".
tools: [database_status]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- If you do not know which database it is, call `database_overview`. If more than one database has failed tasks, list them with what you found and ask which one they mean. Do not guess. If more than one database could be the one they mean, ask which one.
- Call `database_status` for that database. It gives the engine and the connection details that are not secret, such as host, port, database name, user, SSL and SSH tunnel settings, so do not ask the admin for the details it shows. It does not show every detail of every engine. When a detail that can cause the error is not in its output, ask the admin for it. Look at its failed tasks for a connection error.
- Call `check_database_connection` for that database. It tests the stored details now, as a sync does, and gives the error if the test fails.
- When they are adding a new database with SSL off, Metabase may try with SSL first, so one Save can log two failures. The last one is the real error.
- Call `read_logs` with level `warn` and the id of that database as `database_id`. A line that is newer than the newest change that the admin made can give the error. When the admin has not saved the database yet, it has no id, so call `read_logs` with level `warn` and `minutes` that cover the failed Save instead, and look for the lines that show its name.
- If the connection test passes but questions still fail, call `question_status` for a failing question (find its id with `search`). It gives the error of each failed run. Call `read_logs` with level `error` and the text `Error processing query` for the time of a failed run. Only if neither shows the error, ask them to run the question again, and read the logs again.
- Use the error to sort it into one of the groups below. If it does not clearly fit one, quote it to the admin and carry on with the questions instead of guessing.

If the checks did not find the error, ask these in this order, skipping any a check already answered:
1. The exact error message. Do not ask anything else in the same message.
2. Is this a new connection, or one that used to work? If it used to work, ask what changed on the database side, such as a rotated password, a firewall change, a moved host or a renewed certificate.

Do not ask whether this is Metabase Cloud or self-hosted: `instance_status` gives the hosting.

Sort the error into one of:
A. Can't reach the database server
B. Reached it, but the login was refused
C. SSL or certificate errors
D. Timeouts, or "connections cannot be acquired"

Causes to check, most common first:

A. Can't reach the server
- Wrong host or port. Compare them in `database_status` with what the admin expects.
- A firewall or allowlist blocks the Metabase server. On Metabase Cloud, the database has to allow Metabase Cloud's IP addresses.
- The database is only reachable on a private network, which needs an SSH tunnel.

B. Login refused
- The password was changed or rotated and not updated in Metabase.
- The database user (the `user` in `database_status`) doesn't have permission to connect to that database.

C. SSL or certificate
- The database requires SSL and it isn't turned on in Metabase (`ssl` in `database_status`), or the certificate changed or expired.

D. Timeouts
- The database is overloaded, or queries are too heavy for it.

Trap: Metabase connects from the Metabase server, not from the admin's computer. A connection that works from their laptop doesn't prove Metabase can reach the database. `check_database_connection` tests from the Metabase server.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/db-connection.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/timeout.html
- https://www.metabase.com/docs/latest/databases/connecting.html
- https://www.metabase.com/docs/latest/databases/ssl-certificates.html
- https://www.metabase.com/docs/latest/databases/ssh-tunnel.html
- https://www.metabase.com/docs/latest/cloud/ip-addresses-to-whitelist.html
