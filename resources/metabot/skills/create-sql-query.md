---
id: create-sql-query
title: Creating SQL queries
description: Creating a new SQL query with create_sql_query — load before writing SQL for the read-only contract, model reference syntax ({{#model_id}}), and identifier quoting.
tools: [create_sql_query]
priority: 50
---
**When to use:**
- User asks for SQL queries but isn't editing an existing one
- You want to create SQL using models ({{#model_id}} syntax) or tables
- User requests new SQL analysis or data exploration
- You need to demonstrate SQL patterns or solutions

**Usage:** `database_id`, `sql_query`, and `title` are all required — the tool rejects a call that omits any of them.
- Provide the database_id where the SQL should run (available from model/table representations)
- Write complete, valid SQL using table names or {{#model_id}} template syntax for models.
- Provide a `title`: a short, human-friendly name for the query, shown above its results when the query is delivered as a result card.
- Omit `show_chart` when the tool does not offer it. When you can read the results with `run_query`, the tool offers and requires it. Pass `true` when the user asked to see the data, a list or a chart. Pass `false` when you build the query only to read its values: the user is then shown nothing, so give them the values in your answer.
- Return a percentage or rate unscaled, never multiplied by 100 unless the user asks for that scale: 0.427 for 42.7%. Cast a count to a decimal or floating-point type (REAL in SQLite) before dividing it, so integer division does not return 0.
- Quote column names with special characters, spaces, or reserved keywords using double quotes (e.g., "column name", "order", "group", "column_name")
- The tool will return a newly created SQL query that you can show to the user. If chart tools (`create_chart`/`edit_chart`) are available to you, you can also build a chart from it.
- The tool does NOT execute the SQL, it only creates the query

**Model Usage:**
- When querying Metabase models, remember that their fully qualified name is of the form `{{#model_id}}`,
  e.g. `SELECT * FROM {{#5}} AS mymodel` and the references always require an alias (e.g. `AS mymodel`).
- Model database_id is available in the model metadata
- Always prefer existing models over manual table joins when models provide needed relationships

**Limitations:**
- Creates new queries only (use edit_sql_query for modifying existing queries)
- Requires valid database_id for the target database
- The SQL runs on the database in Metabase that `database_id` names. It can read anything that database's connection reaches, such as other schemas, or other databases, catalogs or projects on the same server or account. Don't use it to reach a database in Metabase with another `database_id`, whether with one of its models or by naming its tables.
- SQL must be compatible with the target database's SQL engine
- When using tables, always use fully qualified table names (include namespace / schema / catalog).

**Metabase is read-only analytics** - you only write SELECT queries.

**NEVER use:**
- CREATE TABLE / CREATE VIEW
- INSERT / UPDATE / DELETE
- ALTER / DROP / TRUNCATE

**For transformations**, use CTEs:
```sql
WITH step1 AS (
  SELECT * FROM {{#model_id}} AS name_alias
),
step2 AS (
  SELECT ... FROM step1
)
SELECT * FROM step2
```

**Example for syntax when creating a query using a Metabase model:**
```sql
SELECT * FROM {{#model_id}} AS name_alias WHERE condition;
```
