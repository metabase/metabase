---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb card"
summary: "Manage cards (questions, models, metrics)."
---

# mb card

Manage cards (questions, models, metrics).

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get mbql`: author the dataset_query
- `mb skills get visualization`: choose display and visualization_settings

## mb card list

List cards (questions, models, metrics).

```sh
mb card list [flags]
```

| Flag                 | Description                                                                                                             |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------- |
| `--filter <value>`   | Filter preset: all\|mine\|bookmarked\|database\|table\|archived\|using_model\|using_segment. Default: `all`.            |
| `--model-id <value>` | Required with `--filter database\|table\|using_model\|using_segment`: the ID of that database, table, model or segment. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb card list
mb card list --filter archived --json
mb card list --filter using_model --model-id 42 --json
```

## mb card get

Get a card by id.

```sh
mb card get <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Card id.    |

Examples:

```sh
mb card get 1
mb card get 1 --json
```

## mb card query

Run a saved card and return results (json envelope, or stream CSV/JSON/XLSX via \--export-format).

With `--export-format`, the export streams to stdout, capped at the server\'s download row limit, and `--full`, `--fields`, `--max-bytes`, `--limit` and `--ignore-cache` are refused (exit 2). A stream runs for as long as the server keeps sending. One that sends nothing for 30000 ms, or breaks off, exits 1 and leaves what arrived on stdout, so check the exit code before you use the output.

Without `--export-format`, text output is a table of the rows, and JSON output is the result (`status`, `row_count`, `data: { rows, cols }`, …), which `--full` prints as Metabase sends it. Rows stop at the server\'s row limit; when they\'re cut, `data.rows_truncated` (`pivot_rows_truncated` for a pivot) gives the limit. A cached result carries the time it was computed in `cached`.

```sh
mb card query <id> [flags]
```

| Argument or flag          | Description                                                                                                                                                                                            |
| ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `<id>`                    | Card id.                                                                                                                                                                                               |
| `--export-format <value>` | Bypass the JSON envelope and stream the raw export: csv \| json \| xlsx.                                                                                                                               |
| `--format-rows`           | Streamed exports only: format values as Metabase displays them, column settings included.                                                                                                              |
| `--pivot-results`         | With `--export-format` `csv` or `xlsx`: lay a pivot table\'s rows out as the pivot, with its subtotals; refused when the server has pivoted exports turned off (the `enable-pivoted-exports` setting). |
| `--csv-include-bom`       | With `--export-format csv`: start the file with a UTF-8 byte order mark, so Excel reads it as UTF-8. Needs `exportCsvByteOrderMark` (v63+).                                                            |
| `--parameters <value>`    | JSON array of Metabase parameter objects to pass with the query, in the shape Metabase sends from a dashboard.                                                                                         |
| `--limit <value>`         | Cap rows kept in the JSON envelope; refused with \--export-format.                                                                                                                                     |
| `--ignore-cache`          | Run the query against the database even when a cached result would be served; refused with \--export-format.                                                                                           |

Examples:

```sh
mb card query 1
mb card query 1 --json --limit 20
mb card query 1 --ignore-cache
mb card query 1 --export-format csv > results.csv
mb card query 1 --export-format json > results.json
mb card query 1 --export-format xlsx > results.xlsx
mb card query 1 --parameters '[{"type":"category","value":"A","target":["variable",["template-tag","c"]]}]'
```

## mb card alerts

List alerts watching a card.

Manage them with `mb alert get|update|send|archive`, which take the alert id printed here. `mb alert create` adds an alert, and takes no id.

```sh
mb card alerts <id> [flags]
```

| Argument or flag     | Description                         |
| -------------------- | ----------------------------------- |
| `<id>`               | Card id.                            |
| `--include-inactive` | Include archived (inactive) alerts. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb card alerts 94
mb card alerts 94 --include-inactive --json
```

## mb card create

Create a card (question, model, or metric) from JSON.

The JSON body needs `name`, `display` (the visualization — e.g. table, bar, scalar), `dataset_query` (the query powering the card: the `mbql/query` object itself, not wrapped in another), and `visualization_settings` (`{}` is fine; its keys depend on `display`, and nothing checks them before sending). When `dataset_query` is an MBQL 5 query it is checked against a bundled JSON Schema (print it with `mb schema query`) before sending — fix the reported errors, or pass \--skip-validate to send anyway. Native-SQL and legacy queries are sent unchecked.

```sh
mb card create [flags]
```

| Flag              | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Agent skills:

- `mb skills get native-sql`: author a native SQL dataset_query with parameters

Examples:

```sh
cat card.json | mb card create
mb card create --file card.json
mb card create --body '{"name":"x","display":"table","dataset_query":{...},"visualization_settings":{}}'
mb card create --file card.json --skip-validate
```

## mb card update

Update a card by id (partial).

Patches only the fields you send (any of `name`, `display`, `dataset_query`, `collection_id`, `archived`, …). The keys of `visualization_settings` depend on `display`, and nothing checks them before sending. When `dataset_query` is an MBQL 5 query it is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

```sh
mb card update <id> [flags]
```

| Argument or flag  | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `<id>`            | Card id.                                                                                                               |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb card update 1
mb card update 1 --file patch.json
mb card update 1 --body '{"name":"renamed"}'
mb card update 1 --body '{"display":"bar"}'
mb card update 1 --body '{"archived":true}'
mb card update 1 --file patch.json --skip-validate
```

## mb card verify

Mark a card verified, or withdraw the mark with \--remove.

Records a moderation review on the card (admins only). Verify only what you checked and the user approved. Verified content carries a check mark in the product and ranks higher in search. Each call adds a review and makes it the card\'s most recent one; `--remove` records a review with no status, which withdraws the verification, as does changing the card\'s query. `--text` stores a note with the review. `card get <id> --fields moderation_reviews` reads the reviews, newest first. Prints the review.

The review\'s `status` is `verified`, or `null` after `--remove`.

`mb search --verified` finds only verified content.

```sh
mb card verify <id> [flags]
```

| Argument or flag | Description                                       |
| ---------------- | ------------------------------------------------- |
| `<id>`           | Card id.                                          |
| `--text <value>` | Note stored with the review.                      |
| `--remove`       | Withdraw the verification instead of granting it. |

Needs `contentVerification` (token content_verification).

Examples:

```sh
mb card verify 1
mb card verify 1 --text "Reviewed the joins" --json
mb card verify 1 --remove
```

## mb card archive

Archive (soft-delete) a card by id.

The only way to remove a card, since there\'s no delete. Sets `archived: true`. The card stays readable through `card list --filter archived` and `card get <id>`; `mb card update <id> --body '{"archived":false}'` restores it.

```sh
mb card archive <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Card id.    |

Examples:

```sh
mb card archive 1
mb card archive 1 --json
```
