---
title: Working with JSON
summary: Learn how to unfold JSON columns into separate fields that you can filter on in the query builder.
redirect_from:
  - /docs/latest/data-modeling/json-unfolding
---

# Working with JSON

## JSON unfolding

With [some databases](#databases-that-support-json-unfolding), Metabase can unfold JSON columns into their component fields, which you can then filter on using the query builder.

Here is a table with a column that contains JSON.

![A table with a JSON column](https://cdn.metabase.com/docs/63234e3ce204030046e61492c8574f29db92dc01ba6569c57c16f3b463cfa325/table-with-json-column.png?w=1814&h=460)

Metabase can unfold that JSON column so that each key in the JSON object gets its own column in the table. Here are the unfolded fields of the table with the JSON column pictured above:

![Unfolded fields](https://cdn.metabase.com/docs/619f864b37a0605afa4415e69550147b8c05ba34557ccdc1450733c8fde2e6d4/unfolded-fields.png?w=2286&h=804)

And here are the values as seen in the table:

![Unfolded values](https://cdn.metabase.com/docs/fffb983b81e5ef9eab3872257c2bec9f574b99785fc6344918b4582a5456bcdf/unfolded-values.png?w=1484&h=482)

This unfolding allows you to filter for values found in the original JSON object.

Metabase can also unfold nested JSON objects, but it doesn't unfold arrays. If a key contains an array, Metabase keeps that array as a single field.

Metabase will prefix the unfolded column names with the name of the original column that contained the JSON. You can change the column names in **Admin** > [Table metadata](./metadata-editing.md), or by creating a [model](../models/models.md) and editing the column metadata.

## Databases that support JSON unfolding

- [BigQuery](../../databases/connections/bigquery.md): automatically enabled, applies to `STRUCT` types only.

  If your data is stored in the [STRUCT data type](https://cloud.google.com/bigquery/docs/reference/standard-sql/data-types#struct_type) in BigQuery, you can query the table's nested fields. This is enabled by default. However, Metabase won't unfold JSON stored in BigQuery as the `JSON` type. This is because in BigQuery, nested fields are _part of the table definition itself_, so when Metabase syncs with your BigQuery database, it'll be able to get metadata about any of your tables, including tables with nested fields. Querying nested fields, however, doesn't extend to arrays (REPEATED (STRUCT)) in BigQuery.

- [ClickHouse](../../databases/connections/clickhouse.md): autimatically enabled, applies to columns of the `JSON` type.
- [Druid (JDBC)](../../databases/connections/druid.md)
- [MongoDB](../../databases/connections/mongodb.md): automatically enabled for all nested fields.
- [MySQL](../../databases/connections/mysql.md)
- [PostgreSQL](../../databases/connections/postgresql.md)

## Toggling JSON unfolding for a database

_Admin > Databases > Advanced options > Allow unfolding of JSON column_

If you notice a hit to performance from this JSON unfolding, we recommend turning it off.

To turn off JSON unfolding for a database:

1. Click the **grid** icon in the upper right.
2. Select **Admin**
3. Visit the **Databases** tab.
4. Select the relevant database.
5. Click **Show advanced options**.
6. Toggle **Allow unfolding of JSON columns**.
7. Scroll down and click the **Save changes** button.
8. Click **Sync database schema**.
9. Click **Re-scan field values**.

## Toggling JSON unfolding for a specific column

_Admin > Table metadata > Unfold JSON_

If performance degrades, or you'd rather keep the JSON contained in the original column, you can turn off unfolding for individual fields in their settings.

1. Click the **grid** icon in the upper right.
2. Select **Admin**.
3. Visit the **Table metadata** tab.
4. Select the database that contains the field you want to update.
5. Select the table that contains the field.
6. Select the field containing the original JSON
7. In the **Behavior** section, locate the **Unfold JSON** option and select **Yes** or **No**. If the column was unfolded, Metabase will have hidden this JSON column from view, so if you want the JSON column to be visible again, you'll need to change the column's visibility to **Everywhere**.
8. Scroll to the top and click the **Filter values** button and select **Re-scan this field**.

![Unfolded JSON setting](https://cdn.metabase.com/docs/1f100d57e41062cb01314d5d18b3425dde65f9470b2185529a097c9f0ef9cbe3/unfold-json-setting.png?w=2382&h=2010)

## For JSON unfolding to work, the column's data type must be JSON

For example, if you upload a CSV with JSON in it, you might need to update the data/type in the database. Note that you can't edit the data type via Metabase; you can only change its field type. So even if the field type in Metabase is `Field containing JSON`, if the data/type isn't `JSON`, Metabase won't give you the option to unfold the column. You'll need to change the column type in the database itself.

## Filtering JSON

In the [query builder](../../questions/query-builder/editor.md), Metabase can't parse JSON in columns, so you can only filter by "Is empty" or "Not empty".
