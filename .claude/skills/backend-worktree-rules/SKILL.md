---
name: backend-worktree-rules
description: Rules for remote sync worktrees in the app DB. Covers which tables get `worktree_id`, its foreign and unique keys, the `:hook/worktree-id` model trait, upserts, and the coverage test. Use when adding or changing an app DB table, column, foreign key, unique key or upsert, or a model of a table with `worktree_id`. Preloaded by every `*-backend-expert` agent.
---

# Remote sync worktrees

A worktree is a checkout of a remote sync branch whose content lives in the same tables as the main app, told apart
by `worktree_id` → `remote_sync_worktree (id)`. Worktree 1, `mdb/default-worktree-id`, is the main app. The schema is
the same on H2, PostgreSQL and MySQL/MariaDB.

## Which tables get `worktree_id`

`metabase.app-db.worktree-test` decides every app DB table, each test with its own list:

1. the tables of synced models (`remote-sync/synced-models`) have `worktree_id` and their models derive
   `:hook/worktree-id`;
2. every other table that reaches one of them through a chain of foreign keys does too, but for its allowlist
   (`metabot`, `metabot_prompt`, `permissions`, `sandboxes` and `tenant`, which are of the main app only, shared
   across worktrees like data permissions);
3. every remaining table has an explicit decision: `:scoped` (column and hook, e.g. logs and polymorphic references
   to content such as `revision` or `view_log`), `:unscoped` (neither, e.g. warehouse metadata, users, groups,
   settings, Metabot, transform jobs), or `:worktree-reference` (the column without the hook,
   `remote_sync_worktree_user`, where it is the user's checkout).

A new table fails the test until it lands in one of these, so decide in the same change.

## Adding the column

Follow `resources/migrations/2026/20261128_remote_sync_worktrees.yaml`, which works on every app DB:

- `worktree_id INTEGER DEFAULT 1 NOT NULL`;
- `idx_<table>_worktree_id`, or `idx_<table>_worktree_<column>` for an index on `(worktree_id, <column>)` that also
  serves the queries of one worktree, created before the foreign key so that MySQL makes no index of its own;
- `fk_<table>_worktree_id` → `remote_sync_worktree (id)` `ON DELETE CASCADE`, logs included, which a deleted worktree
  takes with it; a job that sweeps such rows by age, a cleanup or a run timeout, takes `:worktree-scope :each`;
- every constraint and index named explicitly (`uq_`, `fk_`, `idx_`), at most 63 characters.

## Keys

A reference between two worktree tables is a plain foreign key, with no composite one on `worktree_id`, which could not
hold the same way for nullable references; an index on `(worktree_id, <column>)` serves the queries that keep to a
worktree. That a row references only rows of its own worktree is the write
function's check: it reads the referenced rows through its `db.clj`, in the worktree it writes in, before the statement.

Every unique key but the primary key ends with `worktree_id`, since a worktree's copy repeats `entity_id`, names and
paths. Every app DB constraint has a name, on H2 too. On H2, dropping a unique key hands its index to a foreign key on
the same leading column, which keeps the old uniqueness: drop that foreign key first and add it again after the new key.
`metabase.app-db.schema-worktrees-test` checks these rules, and that `v_worktree_table`/`v_worktree_field` have the
columns of their tables plus `worktree_id`, `v_worktree_field` with two more: `field_fk_target_field_id` and
`settings_fk_target_field_id`, the stored and the user-set FK target.

These two views and the four views of copies of tables (`v_workspace_table`, `v_workspace_field`,
`v_worktree_workspace_table` and `v_worktree_workspace_field`) name each column of `metabase_table`, `metabase_field` and
their user settings tables. A changeset that drops, renames or changes the type of such a column drops the six views
first and creates them again after it. PostgreSQL refuses the change while a view reads the column; MySQL makes it and
leaves the view broken.

## Models and upserts

A model of a table with `worktree_id` derives `:hook/worktree-id` (`metabase.models.interface`), which marks the table
for the sandbox and leaves `worktree_id` out of the rows read through the model, so no model or API schema lists it.
The sandbox writes `worktree_id` into every inserted row (callers never pass it) and throws when a write sets another
value. A table with `worktree_id` and no model gets one in `<module>/models/<table>.clj`.

A raw upsert lists `worktree_id` among its key columns, since `ON CONFLICT` names the whole unique key; the sandbox
writes its value.

## Scope and sandbox

`metabase.app-db.worktree/*scope*` is the worktree a thread works in: the default one by default, another one, or every
worktree at once. Bind it with `mdb/with-worktree-scope` and a worktree id, `mdb/with-default-worktree-scope` or
`mdb/with-all-worktrees-scope`; requests bind it from `remote_sync_worktree_user` or the `X-Metabase-Worktree-Id`
header, and every worktree while no worktree but the default one exists and that one has no copy records of Tables.
Setup, migrations and the app DB copy run in every worktree.

Every Quartz job (`task/defjob`) names its `:worktree-scope`: `:main` runs it in the default worktree, the main app,
and `:each` runs it once in each worktree, the default one first, for a sweep of rows every worktree keeps for itself
(log cleanups, run timeouts and reapers, dependency analysis). No job runs in the worktree that scheduled it, so a
feature a worktree can't run on its own schedule, such as alerts, subscriptions, model indexes or transforms, is
refused there, or ignored, as model persistence is.

An endpoint that changes what every worktree shares, such as Databases, synced metadata or settings, has
`{:default-worktree-only true}` in the metadata map of `defendpoint`, which refuses a request in another worktree with a
400 before the body of the endpoint runs. When only some values of a request, or callers other than an endpoint, must
be refused, the write function or hook calls `mdb/check-default-worktree`.

Every Honey SQL query a model compiles goes through `sandbox-worktree-query` (`metabase.app-db.query`). It reads the
app DB only to learn which worktrees have copy records of Tables, outside a transaction, when the last answer of the
process is older than 60 seconds. It gives `funnysql/sandbox-query` a `worktree_id` row filter for each hooked table,
plus, in a worktree other than the default one, `v_worktree_table`/`v_worktree_field` in place of
`metabase_table`/`metabase_field`. The sandbox filters reads (FROM, joins, subqueries, CTEs, unions), UPDATE and
DELETE, and MERGE ON/KEY, and writes the value into inserted rows. It throws for `[:param ...]` values, a CTE named like
a filtered table, an INSERT without a column list or selecting `*`, and an upsert with RETURNING. The hooked-table list
is built once by `init-worktree-tables!` in `mdb/setup-db!`; until then queries are not filtered.

## Copies of tables in a workspace

A transform run on a workspace writes a copy of its target table and leaves the target as it is. Sync describes the
warehouse, so it never records the copy. The copy is recorded in `metabase_table_workspace_copy` and
`metabase_field_workspace_copy`, only through the write functions of
`metabase.warehouse-schema.models.table-workspace-copy`. No transform run calls them yet.
The stored Table and Field rows keep describing the warehouse.

- For now the views read only the copy records of the default worktree, and every worktree reads those. While
  this process knows of such records, the default worktree reads `v_workspace_table`/`v_workspace_field` in place of
  `metabase_table`/`metabase_field`, and another worktree `v_worktree_workspace_table`/`v_worktree_workspace_field` in
  place of `v_worktree_table`/`v_worktree_field`. In them the Table is active, and a top-level Field has the copy's
  name, types and analysis, and is active only when the copy has it.
- Each write of copy records, and the archive step of sync, first locks the stored rows of its Tables with
  `SELECT ... FOR UPDATE`, in the order of their ids, and a write refuses an archived Table.
- A process learns of copy records when it writes one, from `mdb/add-copy-worktree!`, which a writer calls once before
  its insert, in the transaction of the insert. Outside a transaction, it asks the app DB again which worktrees have
  records when its answer is older than 60 seconds; inside a transaction it uses its last answer, however old.
- `mdb/with-stored-rows-scope` reads the stored rows in the default worktree, without the records. Sync, its jobs, and
  code that compares rows with the warehouse or reads a row in order to write it run in it; a write of a Table or
  Field compares its changes with the stored row. `mdb/with-stored-rows` reads the stored rows in the thread's own
  worktree; the serialization store reads through it.
- What Metabase keeps of the values of a table, such as list values, cached results and dependency statuses, is keyed
  by, or marked from, the ids of the copy records, so that a new run of the transform gets new values.

In a worktree other than the default one, `v_worktree_field` computes `fk_target_field_id`, so no index serves a filter
on it. A query that finds Fields by their FK target filters on `fk_target_field_id` and, for the index, on the column
that `warehouse-schema/field-fk-target-column` or `warehouse-schema/settings-fk-target-column` returns: the view's
`field_fk_target_field_id` and `settings_fk_target_field_id`, the stored and the user-set FK target, or in the default
worktree both `fk_target_field_id`. It takes one UNION ALL branch or one EXISTS per distinct column, and keeps the
branches of a UNION ALL that returns rows disjoint. `warehouse-schema/targeting-field-ids-query` is that query for the
ids of the Fields that target given Fields. `:model/Field` drops the two view columns from the rows it reads.
