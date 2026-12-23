---
id: troubleshoot-cant-see-data
title: Someone can't see a table, question or dashboard
description: Someone can't see a table, question, dashboard or collection they should, sees data they shouldn't, sees fewer rows than expected, or gets a "permission denied" error.
tools: [permission_status, read_logs]
priority: 50
---
Ask one question at a time, and skip any the admin has already answered.

Check first:
- Call `read_logs` with level `warn` and the text `403`. The path shows which dashboard, question or table was refused (like /api/dashboard/12). A query permission error ("You do not have permissions to run this query") doesn't say which question.
- When you know the affected person, call `permission_status` for them, on the collection of the question or dashboard, and on the data that it reads. For a question built in the query builder, check each table that it reads. For a SQL question or a SQL model, check the database with `database_id` and read the line about saved SQL questions: one group alone must give View data on every table of the database, also on tables that the SQL does not use. `question_status` says if a question or model is written in SQL. `question_status` gives the collection and the database of a question, and `read_resource` the collection of a dashboard (`metabase://dashboard/{id}`) and its questions (`metabase://dashboard/{id}/items`). When only some cards of a dashboard fail, check the collection of each of those questions: it can be another collection than that of the dashboard. When the admin names only a group, call it for the group. It shows whether the account is active or an admin, the access and the group that gives it, and the row and column security, connection impersonation and database routing that apply. Don't ask the admin for these.
- A question can be based on other questions or models, and these on others. The person needs access to the collection of each one underneath. If they can't open one, the error names its id, as in "You do not have permissions to view Card 35": call `question_status` with that id to get its collection. Without that error, go down one level at a time: `read_resource` on `metabase://question/{id}/sources` or `metabase://model/{id}/sources` lists only the direct source. Check the collection of each source with `permission_status`. The list leaves out questions and models that are joined, or that a SQL question refers to. `read_resource` on the question itself shows them: a SQL question refers to one by its id, but a join has only an entity id, so ask the admin which question or model is joined.
- When a question or model underneath is written in SQL, also check the database with `database_id`. If saved SQL questions are refused there, a question based on one can be refused too, but not always. Name View data as the cause only when the error says that the person can't run the query or can't view the data of a table.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Who is affected? Can an admin see it? If nobody can see a table, load the `troubleshoot-sync-scan` skill instead.
2. Is it data (a table or query results), or saved content (a question, dashboard or collection)?
3. Does it involve row and column security, an embed or a public link? If embedded, which kind of embed (guest, legacy static, modular/SDK with sign-in, or full app). A guest embed is a modular embed or a React SDK component, such as StaticDashboard, that loads with a signed token and no sign-in. Only for a modular/SDK embed with sign-in or a full app embed, ask which user or group the embed signs in as.
4. The exact error message, such as "permission denied".

Causes to check, most common first:
- A person gets the most permissive access across all their groups. If someone sees too much, look in `permission_status` for the group that gives the access.
- Collection access and data access don't match: they can open the dashboard but its cards show no access. Or a card is saved in a collection that they can't open. Check both with `permission_status`.
- Row and column security filters what they see. When its policy uses a question, they see only the rows and columns that this question returns: read it with `read_resource`. Row and column security doesn't apply to SQL questions, and people with SQL access aren't limited by it.
- A guest or legacy static embed, or a public link, has no Metabase user, so groups, permissions and row and column security don't apply. Its viewers see the rows the dashboard or question shows with its filters, and for an embed, narrowed by the locked parameters of the token. For an embed, check which parameters are locked and the values the token passes. Missing data there is not a Metabase permissions problem, with one exception: a database with database routing refuses all their queries with "This database does not allow anonymous access.", unless **Allow anonymous access** is on. To check it, call `read_logs` with level `warn` and the text `Refusing an anonymous query`: the line names the database. The admin turns it on in Admin > Databases, in the **Database routing** section of that database. Their queries then go to the router database, never to a destination database.
- A "permission denied" error from the database itself is about the database user Metabase connects with, not Metabase permissions.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/cant-view-or-edit.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/data-permissions.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/row-and-column-security.html
