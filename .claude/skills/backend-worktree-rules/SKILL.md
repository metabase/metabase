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
   `remote_sync_worktree_user`, where it is the user's checkout, and `workspace`, where it is the worktree whose
   workspace the row is: nullable, unique, and with no `ON DELETE` action, because the delete of a worktree tears the
   workspace down in the warehouse first).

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
`metabase.app-db.schema-worktrees-test` checks these rules, and that the views that stand in for `metabase_table` and
`metabase_field` have the columns of their tables plus `worktree_id`: `v_worktree_table`/`v_worktree_field`, and
`v_worktree_table_copies`/`v_worktree_field_copies`, which show the copies of tables (see Copies of tables in a
workspace). The Field views have two more: `field_fk_target_field_id` and `settings_fk_target_field_id`, the stored and
the user-set FK target. Each view names every column of its table, so a new column needs a new version of both views
of that table.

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
header, and every worktree while no worktree but the default one exists, unless workspace mode is on
(`workspaces/workspace-mode?`), in which the default worktree can have copies (below) and a request runs in it. Setup,
migrations and the app DB copy run in every worktree.

Every Quartz job (`task/defjob`) names its `:worktree-scope`: `:main` runs it in the default worktree, the main app,
and `:each` runs it once in each worktree, the default one first, for a sweep of rows every worktree keeps for itself
(log cleanups, run timeouts and reapers, dependency analysis). No job runs in the worktree that scheduled it, so a
feature a worktree can't run on its own schedule, such as alerts, subscriptions, model indexes or transforms, is
refused there, or ignored, as model persistence is.

Every Honey SQL query a model compiles goes through `metabase.app-db.worktree/sandbox-worktree-query`, which
`metabase.app-db.query` calls before Funny SQL compiles the query. It reads the app DB only for the copies fact of the
scope (below), and only when the query names `metabase_table` or `metabase_field`: the sandbox forces the substitution
of those tables, a delay, when it meets one. It gives `funnysql/sandbox-query` a `worktree_id` row filter for each
hooked table, plus, in a worktree other than the default one, `v_worktree_table`/`v_worktree_field` in place of
`metabase_table`/`metabase_field`: the rows that are no part of a copy, with the values of the worktree's row of
`metabase_table_user_settings` or `metabase_field_user_settings` over the synced ones. The sandbox filters reads (FROM,
joins, subqueries, CTEs, unions), UPDATE and DELETE, and MERGE ON/KEY, and writes the value into inserted rows. It
throws for `[:param ...]` values, a CTE named like a filtered table, an INSERT without a column list or selecting `*`,
and an upsert with RETURNING. The hooked-table list is built once by `init-worktree-tables!` in `mdb/setup-db!`; until
then queries are not filtered.

## Copies of tables in a workspace

A transform run on a workspace writes a copy of its target table and leaves the target as it is. The copy has a
Table row and Field rows of its own, which plain sync writes. A row of `table_remapping` belongs to a worktree
(`:hook/worktree-id`) and holds the Tables of both sides: `from_table_id`, the target, and `to_table_id`, the copy,
with `synced_at`, the time of the copy's last sync. A remapping is linked when both ids are set. Its unique keys end
with `worktree_id`, so each worktree has its own copy of a target. The stored Table and Field rows of the target keep
describing the warehouse.

- The rows of a copy hold no place in the warehouse. The Table row of a copy has the `schema` and `name` of its target,
  and `to_db`, `to_schema` and `to_table_name` of the remapping alone say where the copy is, on every driver. Sync
  finds the warehouse table of a copy's row as it finds any remapped table (`sync/fetch_metadata`), and the query
  processor rewrites the queries that analysis runs. Never store the copy's own schema or name on its rows: a Table
  row has two levels, a remapping three, and a copy on MySQL is in another database.
- The rows of a copy name their worktree and their target: `metabase_table.remapping_worktree_id` and
  `remapping_target_table_id`; `metabase_field.remapping_worktree_id` and `remapping_target_field_id`. The target's
  rows have none. A copy's rows get `remapping_worktree_id` at their insert, from the scope (below), and keep it for
  their life; the link writes the target ids. Unique keys
  `(remapping_target_*_id, remapping_worktree_id)` allow one copy of a target per worktree. None of
  these columns is a foreign key. A key from `metabase_table` or `metabase_field` to itself puts the delete of a Table
  or a Database that has a copy over the 30 tables of a cascade on MySQL 9, and a key to `remote_sync_worktree` adds
  the Tables and every table under them to the delete of a worktree. So code deletes the rows of copies with what
  they belong to: `table/delete-tables!` deletes the copies of the Tables that it deletes, and
  `delete-remote-sync-worktrees!` deletes the copies of its worktrees (`table/delete-copies-of-worktrees!`).
- The key of Table names is `idx_unique_table (db_id, name, unique_table_helper)` alone. The generated
  `unique_table_helper` is the schema for a row that is no part of a copy, and the schema with the worktree for a
  copy's row, so each worktree has at most one copy's row with the names of a Table, and sync's insert of a Table
  (`ensure-table!`) retries on the key for a copy as for a Table. Add no other unique key on the names of a Table.
- `mdb/with-copy-rows-scope` with a worktree id reads and writes the Table and Field rows of the copies of that
  worktree as they are stored, and no other Table or Field row; a row inserted in it is a copy's row of that worktree.
  Of the scopes of one worktree, it is the only one that finds a copy's Table by name (the scope of every worktree
  finds it beside the target's row), and it is the scope in which a copy is synced. The functions of
  `metabase.sync.core` keep it when their caller has bound it, and `mdb/with-stored-rows` does too.
- A thread follows the remappings and copies of its own worktree, and of the default worktree in the scope of every
  worktree. A worktree follows no copy and no remapping of another worktree, and a table that it has no copy of is the
  real table. In the scope of the stored rows a thread follows none, and in `mdb/with-copy-rows-scope` those of the
  worktree of the scope. Ask `mdb/copies-worktree-id`, and decide this in no other place.
- The copies fact: whether the worktree of a scope has copies (`mdb/worktree-copies?`), false in the scope of every
  worktree. A scope of one worktree reads it at its first use, at most once, through the multimethod
  `mdb/read-copies?`, whose method in the TableRemapping model reads whether the worktree has a remapping, and for the
  default worktree only in workspace mode; with no method it is false. A nested scope of the same worktree, and a
  future that inherits the scope, share it; nothing keeps it after the scope ends, and a thread with no bound scope
  reads it at each use. The write functions of the TableRemapping model correct it: an upsert and a link set it
  (`mdb/copies-written!`), until a rollback of the open transaction; a delete clears it (`mdb/copies-deleted!`), so
  the next use reads it again. A scope reads its own writes, also in a transaction, and sees the writes of another
  thread or node only when it starts after them.
- While the worktree has copies, a scope of it reads `v_worktree_table_copies`/`v_worktree_field_copies` in place of
  `metabase_table`/`metabase_field`, the default worktree too. Each view is one `select`: for each worktree, the stored
  rows with no `remapping_worktree_id`, left-joined once to the copy row of that worktree, on the whole unique key of
  the copies, and to the worktree's user settings. The default worktree gets its stored rows with no user settings over
  them, as it reads them without copies. Never join with `OR` or a `CASE`: one reader follows one worktree. The views
  compare no names and do not read `table_remapping`. The Table of a target takes the copy's `active` and sync state; a
  top-level Field of a target takes the matched copy Field's warehouse columns, analysis and `active`. Copy rows are
  not rows of their own there. A worktree with no row in `remote_sync_worktree` reads no Table and no Field.
- `:model/Table` and `:model/Field` leave the link columns out of the rows they read, and the change log, SerDes and the
  audit log skip them. `metabase-enterprise.workspaces.db` reads them on the tables, and the write functions of the two
  models write them (`table/set-copy-links!`, `table/clear-copy-links!`, `field/set-copy-links!`,
  `field/clear-copy-links-of-tables!`), both without the model hooks and in `mdb/with-all-worktrees-scope`, which
  filters no row: the rows of targets and of the copies of any worktree are read and written together. The link writes
  only the copy's rows, in its transaction, for the Fields that the two Tables have then: each top-level Field of the
  copy names the top-level Field of the target that sync matches to it by name (`sync/match-fields`: the exact name,
  then the lower-cased name, the active Field before a retired one), or none. One `UPDATE` with `CASE` per partition
  writes each table. The link marks the copy's Table active. The repointing of a linked remapping ends the link, and
  deletes the copy's Table with its Fields (`table/delete-tables!`, in the scope of the copies of its worktree). The
  delete of a remapping locks it first, so that a link that is not committed ends before it, and then deletes the rows
  of the copy at its place, linked or not. So no row of a copy outlives its remapping. A sync of a copy that ends
  without a link leaves the rows that it wrote for the next sync; no reader gets them. A Field that either Table gets
  after the link reads as stored until the next link.
- A column that only the copy has is a Field of the target too: `sync-copy!` (below) inserts an inactive Field of the
  target for it (`sync/ensure-fields!`) before the link, which reads active while the copy has the column, and which the
  end of the link leaves. A column that only the target has gets an inactive Field of the copy in the same way, which a
  later sync of the copy leaves inactive and makes active when the copy gets the column. So each Field view is one
  `select` over `metabase_field`: keep it without `UNION ALL`, which makes a join through it read every Field.
- Only the write functions of `metabase-enterprise.workspaces.models.table-remapping` link (`link-table-remappings!`)
  and end a link (the upsert that repoints a remapping, and the deletes), and only they write
  `remapping_target_table_id` and `remapping_target_field_id`; a copy's row gets `remapping_worktree_id` at its insert,
  from the copy-rows scope. A link and the end of a link publish the update event of the target Table with no changed
  column. `metabase-enterprise.workspaces.table-copy/sync-copy!` syncs a copy, in the scope of the copies of the
  thread's worktree, and links it.
- A transform run on a workspace describes the copy that it wrote with `sync-run-copy!`, in place of a sync of its
  target: a run changes no stored row that exists, and inserts an inactive stored Table for a target that the warehouse
  does not have, and an inactive stored Field for each column that only the copy has. After the start,
  `sync-unlinked-copies!` does the same for each remapping of the default worktree that is not linked, on the thread of
  quick tasks. The delete of the table of a transform drops the copy and marks the copy's Table inactive
  (`deactivate-copy!`); the stored row of the target and the remapping stay.
- Without copies, a scope of one worktree reads the stored Table and Field rows with a filter on
  `remapping_worktree_id is null`, which keeps every row of a copy out; the filter is always on, so a copy row of
  another worktree never reads as a Table of its own.
- The workspace remapping store (`metabase-enterprise.workspaces.remapping.core`) reads the remappings of the worktree
  that `mdb/copies-worktree-id` gives, so the QP and the native SQL rewrite follow them, and none where it gives no
  worktree; it writes in the thread's worktree. The default worktree follows remappings only in workspace mode
  (`MB_WORKSPACES_ENABLED=true`), and outside it reads them with no statement. Functions that read the remappings of
  every worktree bind `mdb/with-all-worktrees-scope` and say so in their docstring.
- `mdb/with-stored-rows-scope` reads and writes the stored rows that describe the warehouse, in the default worktree:
  no copy in the place of its target, and no row of a copy (a filter on
  `remapping_worktree_id is null`, which also keeps an update or delete by id off a copy's row). Sync, its jobs, the
  copy of metadata between Metabases, and code that compares rows with the warehouse or reads a row in order to write
  it run in it; a write of a Table or Field compares its changes with the stored row. `mdb/with-stored-rows` does the
  same in the thread's own worktree, keeps a copy-rows scope, and changes nothing in the scope of every worktree; the
  serialization store reads through it. So a full sync and the metadata copy
  never read or write a copy's row, and never list a copy as a Table.
- A full sync follows no remapping: it reads, samples and scans the tables of the warehouse, and retires the Table of
  a target that the warehouse does not have. It stores no Table for a table of a workspace isolation schema
  (`driver.u/workspace-isolated-schema?`, the `mb__isolation_` prefix), on a workspace instance too: the transform run
  that writes a table there describes it. The worktrees that follow a copy of it still list it, since `active`
  comes from the copy's row. It does not archive a Table that a linked remapping of any worktree names as its target
  (`workspaces/linked-table-ids-of-database`): the rows of the copy read its names from that Table.
- A driver that samples a table by its schema and name, with no query to remap (`driver/table-rows-sample`), gets the
  names that the remapping gives (`sync/analyze/fingerprint`). The `db` level is not passed to it.
- The list values of a Field of a linked target are the full FieldValues of the copy's Field of the worktree that the
  thread follows (`workspaces/copy-field-ids` maps the ids). The key of cached results takes that worktree, when it is
  not the default one, and the `[id synced_at]` pairs of that worktree's linked remappings in the Database of
  the query, so two worktrees that follow different remappings get different keys. The update event of the target
  Table marks what depends on it.

The Field views compute `fk_target_field_id`, so no index serves a filter on it where a thread reads Fields through a
view (`mdb/reads-field-view?`): in a worktree other than the default one, and in the default one while it has copies.
A query that finds Fields by their FK target filters on `fk_target_field_id` and, for the index, on the column that
`warehouse-schema/field-fk-target-column` or `warehouse-schema/settings-fk-target-column` returns: the view's
`field_fk_target_field_id` and `settings_fk_target_field_id`, the stored and the user-set FK target, or where the
thread reads the table both `fk_target_field_id`. It takes one UNION ALL branch or one EXISTS per distinct column, and keeps the
branches of a UNION ALL that returns rows disjoint. `warehouse-schema/targeting-field-ids-query` is that query for the
ids of the Fields that target given Fields. `:model/Field` drops the two view columns from the rows it reads.
