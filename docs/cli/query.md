---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb query"
summary: "Run, compile, or inspect an ad-hoc MBQL or native query."
---

# mb query

Run, compile, or inspect an ad-hoc MBQL or native query.

Reads a JSON query body from \--body, \--file, or stdin and runs it. MBQL 5 is Metabase\'s structured query format, shaped {\"lib/type\": \"mbql/query\", \"database\": &lt;database id>, \"stages\": [{\"lib/type\": \"mbql.stage/mbql\", \"source-table\": &lt;table id>, \"aggregation\": [[\"count\", {}]]}]} with ids from `mb database list` and `mb table list`; it is checked against a bundled JSON Schema before sending, and `mb schema query` prints that schema. With \--db-id the input is SQL instead, from \--sql or \--file, or from stdin when neither is given; \--sql with \--file is refused, and stdin piped beside either is not read. Under \--api-key -, stdin holds the key, so pass the SQL with \--sql or a \--file path. The CLI builds {\"lib/type\": \"mbql/query\", \"database\": &lt;\--db-id>, \"stages\": [{\"lib/type\": \"mbql.stage/native\", \"native\": &lt;the SQL>}]} from the SQL and sends that query down the path a JSON body takes, in every mode. A query with {% raw %}{{…}}{% endraw %} template tags needs the JSON body. \--dry-run checks the body without running it: the local schema check, then the server compiles it to native SQL without touching the warehouse. It prints {ok, errors:[{path, message}], sql} and exits 0 when the query compiled, 2 when either check rejected it. Legacy MBQL 4 and legacy native bodies skip the local check. \--compile prints the native query the server compiles the body to, \--metadata the databases, tables, source cards, fields and snippets the body touches (a source card under cards on a server with `queryMetadataSourceCards` (v66+), as a card__&lt;id> table in tables elsewhere), and \--export-format streams the rows as csv, json or xlsx; the three are mutually exclusive with each other and with \--dry-run. An export takes its column formatting and pivot layout from \--visualization-settings, since an ad-hoc query has no card to read them from: \--pivot-results needs their pivot_table.column_split. It refuses \--full, \--fields and \--max-bytes. A stream runs for as long as the server keeps sending. One that sends nothing for 30000 ms, or breaks off, exits 1 and leaves what arrived on stdout, so check the exit code before you use the output. An MBQL 5 query inside a legacy `{"type": "query", "query": …}` envelope is refused before sending, and \--dry-run refuses \--skip-validate. \--compile and \--dry-run need native query permission on the database and access to every table and card read, or the server refuses with 403 (exit 1). Other exits: 2 for a bad flag or a body with neither `lib/type` nor `type`, 1 for a server error once the local check passed.

A local error\'s `path` is a JSON Pointer into the body, and a server rejection is one error with `path` `""`. `--compile` prints `{query, params}`, plus `collection` for a document database; `params` is null for a SQL driver, which inlines them. Text `--compile` prints the query alone.

An export is capped at the server\'s download row limit; with it, `--json` and `--format` set only an error\'s shape. A run caps an unaggregated query at the server\'s row limit, which `--compile` doesn\'t show. `--metadata` covers the source table, the tables its foreign keys reach and the fields of template tags and snippets; with `--full` most exceed the default `--max-bytes`.

The `create` and `update` commands of [card](card.md), [transform](transform.md), [measure](measure.md), [segment](segment.md) and [data-action](data-action.md) run the same check on the query in their body: a card\'s or data action\'s `dataset_query`, a transform\'s `source.query` (when `source.type` is `"query"`), and a measure\'s or segment\'s `definition`. A failure exits 2 the same way, and each command takes `--skip-validate`. Legacy MBQL 4 queries and Python transform sources aren\'t checked.

```sh
mb query [flags]
```

| Flag                               | Description                                                                                                                                                                                            |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `--file <value>`                   | Path to JSON body file; with \--db-id, a SQL file.                                                                                                                                                     |
| `--sql <value>`                    | SQL to run on the \--db-id database.                                                                                                                                                                   |
| `--db-id <value>`                  | Id of the database to run SQL on; the input is then SQL from \--sql, \--file or stdin.                                                                                                                 |
| `--dry-run`                        | Check the body and compile it on the server to native SQL without running it; prints {ok, errors, sql}.                                                                                                |
| `--compile`                        | Print the native query the server compiles the body to, instead of running it.                                                                                                                         |
| `--metadata`                       | Print the databases, tables, source cards, fields and snippets the body references, instead of running it.                                                                                             |
| `--pretty`                         | With \--compile: format the native query for reading, as the server does by default; \--no-pretty compiles to one line.                                                                                |
| `--export-format <value>`          | Bypass the JSON envelope and stream the raw export: csv \| json \| xlsx.                                                                                                                               |
| `--format-rows`                    | Streamed exports only: format values as Metabase displays them, column settings included.                                                                                                              |
| `--pivot-results`                  | With `--export-format` `csv` or `xlsx`: lay a pivot table\'s rows out as the pivot, with its subtotals; refused when the server has pivoted exports turned off (the `enable-pivoted-exports` setting). |
| `--csv-include-bom`                | With `--export-format csv`: start the file with a UTF-8 byte order mark, so Excel reads it as UTF-8. Needs `exportCsvByteOrderMark` (v63+).                                                            |
| `--visualization-settings <value>` | With \--export-format: JSON object of visualization settings; column settings shape \--format-rows, pivot_table.column_split the \--pivot-results layout.                                              |
| `--skip-validate`                  | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server.                                                                                 |

Takes the [output](start.md#output-flags), [body](start.md#body-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get mbql`: body shape, clause rules, and the dry-run loop
- `mb skills get native-sql`: native SQL bodies and their template tags

Examples:

```sh
mb schema query
cat q.json | mb query --dry-run
mb query --file q.json
mb query --file q.json --compile
mb query --file q.json --compile --no-pretty --format text
mb query --file q.json --metadata --json
mb query --file q.json --export-format csv > rows.csv
mb query --file pivot.json --export-format xlsx --pivot-results --visualization-settings '{"pivot_table.column_split":{"rows":["category"],"columns":["status"],"values":["count"]}}' > pivot.xlsx
mb query --file q.json --skip-validate
mb query --sql "select count(*) from orders" --db-id 1
mb query --file report.sql --db-id 1
cat report.sql | mb query --db-id 1 --export-format csv > out.csv
```
