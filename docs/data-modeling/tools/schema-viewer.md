---
title: Schema viewer
summary: Visualize relationships between tables in your database using an entity-relationship diagram (ERD).
redirect_from:
  - /docs/latest/data-studio/schema-viewer
---

# Schema viewer

_Data Studio > Schema viewer_

{% include plans-blockquote.html feature="Schema viewer" %}

The schema viewer helps you understand relationships between tables in your database.

![Schema viewer](https://cdn.metabase.com/docs/be8fc6d0926b0e1a31ac8161f311a5d3576b303b544e57098b74f28da1cf43db/schema-viewer.png)

If you're looking for a visual representation of dependencies between _Metabase entities_ (questions, metrics, etc.) and their underlying tables, check out the [dependency graph](graph.md) instead.

## What the schema viewer shows

For a particular schema (or for the whole database, if your database doesn't have schemas), the schema viewer will display:

- All tables and fields in the schema, including hidden ones
- Database names for tables and fields (not their display names in Metabase)
- Database types for fields
- Foreign key relationships _set in Metabase_ (as lines between tables)
- Entity keys _set in Metabase_

The schema viewer displays relationships based on the [Foreign Key semantic type](../metadata/metadata-editing.md) defined in Metabase, not based on constraints defined directly in your database. However, during [database sync](../../databases/sync-scan.md), Metabase automatically maps database foreign key constraints to foreign key semantic types, so in most cases you won't need to set these manually.

If you've defined additional foreign key relationships in Metabase table metadata that don't have corresponding database constraints, the schema viewer will display those as well.

Similarly, the schema viewer displays entity keys based on the [Entity Key semantic type](../metadata/metadata-editing.md) defined in Metabase, not on primary key constraints in your database. During sync, Metabase automatically maps database primary keys to entity key semantic types, so they'll usually match. If you've manually set an entity key on a field that isn't a database primary key, the schema viewer will display that as well.

## Using the schema viewer

To see the table relationships in the schema viewer:

1. Go to **Data Studio > Schema viewer**.
2. In the top left, select a database.
3. (For databases that have schemas) Select a schema.

You can also open the schema viewer from a table. In **Data Studio > Connected data**, select a table, then click the **three-dot** menu > **View schema**.

In the schema viewer, you can:

- Use the mini-map in the bottom right to focus on specific parts of your schema.
- Search for a table and center the schema viewer on that table.
- Drag and rearrange the tables. To have Metabase arrange the tables for you, click **Auto-layout** in the bottom left.
- Click a table header to open an info panel with the table's description, owner, and fields.
- Click a foreign key field to navigate to the connected table. If the connected table is in another schema, Metabase will add the table to the diagram.

## Permissions for schema viewer

The schema viewer is part of Data Studio, which only people in the Admin or [Data Analysts](../../people-and-groups/managing.md#data-analysts) groups can access.

To select a schema in the schema viewer, Data Analysts also need at least [query builder](../../permissions/data.md#create-queries-permissions) permissions for one or more tables in that schema.

## Further reading

- [Managing tables](../metadata/managing-tables.md)
- [Table metadata](../metadata/metadata-editing.md)
- [Syncs and scans](../../databases/sync-scan.md)
- [Dependency graph](graph.md)
