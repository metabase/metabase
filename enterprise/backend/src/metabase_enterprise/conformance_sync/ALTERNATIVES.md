# Alternatives that are not built

This file records designs that we examined and did not build. Each one can be explored later.

## 1. Hold the metadata on the group, not on a sample table

**Status:** not built. Written 2026-11-29.

### Summary

Today a group has no fields of its own. One table of the group, the sample table, holds the fingerprints, the types
and the value lists. The other tables point to its fields. The code calls this table the Canonical Table
(`canonical_table_id`, `canonical_field_id`).

In the alternative, the group has its own field rows. Each real field points to a group field and reads its metadata
from there. The sample table is then only the table that analysis queries.

### Why the current design is a problem

1. **The label is wrong.** The sample table has no authority. It is one of several equal tables.
2. **The group page is the page of one table.** A name or description that an admin types there is saved on that
   table only. The other tables do not get it.
3. **The fingerprint is made one time, from one table.** For partitions, sync picks the table with the largest name.
   That table can be empty.
4. **The sample does not move forward.** Sync keeps its choice while that table is visible and open.
5. **Copies diverge.** Sync copies the semantic type to the other tables one time. A later change on the sample does
   not reach them, unless the field is a Shared Field.
6. **The group has no stable identity.** Its key includes the column list. A column change makes a new group.

### Schema

| Today | Alternative |
|---|---|
| The group row has `canonical_table_id` | The group row has `sample_table_id`. Only analysis uses it. |
| No rows for the fields of a group | New table `metabase_group_field`: one row for each column of the group |
| A member field has `canonical_field_id` and `values_source_field_id` | A member field has one pointer, `group_field_id` |
| Fingerprint, type and formatting are on the fields of the sample table | They are on the group field |
| `is_shared` is copied to each field of each shard | `is_shared` is one value on the group field |
| The value list is on the field of the sample table | The value list belongs to the group field |
| The group key includes the column list | The group key is the pattern or the declaration. The columns can change. |

A group field holds: path, base type, fingerprint and its version, semantic type, filter widget type, display name,
description, formatting, and the shared mark.

A real field keeps the data that is true for its table only: database type, position, primary key, foreign key. It
also keeps `is_customized` and its own values, for a table that must differ from the group.

A partitioned table inside a sharded schema needs two levels. The partition group of one shard has group fields.
These point to the group fields of the table of the sharded schema. Type and formatting come from the top level.
Values come from the nearest level. For a Shared Field, values come from the top level.

### Code

**Sync**

- The grouping step makes and updates the group fields from the columns. It does not elect a table that holds
  metadata.
- Fingerprint and classify write to the group field. They query the sample table. The sample can be "the newest
  partition that has rows".
- Analysis can run again when the sample moves.
- This code is removed: the copy of types to the member tables, the copy of fingerprints and value lists when the
  sample changes, and the copy of presentation for Shared Fields.

**Read**

- The metadata provider (`metabase.lib-be.metadata.jvm`) joins the group field. It takes fingerprint, type, name and
  formatting from the group field, unless the real field has an override.
- The Field API returns the effective values and marks the inherited ones.
- Filter values are found through the group field.

**Write**

- An edit on the group page changes one row. It applies to all members.
- An edit on a field of a member table is refused, or it is stored as an override.

**API and UI**

- New endpoints read and edit a group and its fields.
- The group entry in the table tree opens a group page with a field list. The page of the sample table with
  `?group=` is removed.
- The page of a member table shows inherited values as inherited.

### What is more difficult

1. **Feature off.** Today `dissolve-groups!` clears pointers. With group fields, the names, descriptions and
   formatting are on the group. The cleanup must copy them to each real field, or they are lost.
2. **OSS and enterprise.** The group field table and the join in the metadata provider are OSS code, because they are
   the data layer and the read layer. Each query uses the metadata provider. A change there needs performance tests.
3. **Serialization.** Group fields hold text that people wrote. They need export and import. Today the feature
   exports nothing.
4. **Identity.** A group must stay the same group when its columns change. The rule becomes "same pattern, the
   columns can differ".

### What it gives

- No Canonical Table. All tables of a group are equal.
- Support for small differences between members. A table with one more column is a member with one field that has no
  group field.
- One home for the fingerprint, a sample that can move, and no copies that diverge.
- A Shared Field is one mark. No mirroring.
- The names become true. A partitioned table is an object with its own fields, not a label on one of its partitions.

### What stays valid from the current build

- Declarations (manual grouping). A declaration is already an object above the tables.
- Close rules. They are keyed by database and pattern.
- The split into data layer, read layer and logic layer.
- The table tree entries. They open a different page.

### Open questions

1. Is an edit on a member field refused, or is it an override?
2. Does the group page show the fields that only some members have?
3. Is a value list for each shard stored on the partition-level group field, or on the top-level group field with a
   shard key?
4. Which event starts a new fingerprint: a new sample, a schedule, or both?
