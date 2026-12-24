---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb upload"
summary: "Upload CSV files into Metabase."
---

# mb upload

Upload CSV files into Metabase.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

`mb upload csv` creates a table, and `mb upload append` and `mb upload replace` change a table that a CSV upload created. On a server with `uploadSizeLimit` (v64+), a file can be at most 50 MB.

## mb upload csv

Upload a CSV file as a new table and model.

Uploads the CSV to the server\'s configured uploads database, creating a new table plus a model over it, and prints the new model id and table id. An admin sets that database and its schema for the whole server, so you can\'t choose them per call: `mb setting get uploads-settings --json` shows them to an admin, and a `db_id` of `null` means uploads are off. The server then answers `The uploads database is not configured.` \--collection places the model only.

An admin sets the uploads database and its schema in **Admin** > **Settings** > **Uploads**.

```sh
mb upload csv [flags]
```

| Flag                   | Description                                        |
| ---------------------- | -------------------------------------------------- |
| `--file <value>`       | Required. Path to the CSV/TSV file to upload.      |
| `--collection <value>` | Target collection id, or \'root\' (default: root). |

Examples:

```sh
mb upload csv --file data.csv
mb upload csv --file data.csv --collection 5
mb upload csv --file data.csv --json
```

## mb upload append

Append a CSV file\'s rows to an existing uploaded table.

Inserts the rows of the CSV into the table with the given id. The table must have been created by a CSV upload and the CSV columns must match. `Uploads are not enabled.` means the server has no uploads database set.

```sh
mb upload append <id> [flags]
```

| Argument or flag | Description                                   |
| ---------------- | --------------------------------------------- |
| `<id>`           | Target table id.                              |
| `--file <value>` | Required. Path to the CSV/TSV file to upload. |

Examples:

```sh
mb upload append 42 --file more-rows.csv
mb upload append 42 --file more-rows.csv --json
```

## mb upload replace

Replace an existing uploaded table\'s rows with a CSV file.

Replaces the contents of the table with the given id with the rows of the CSV. The table must have been created by a CSV upload and the CSV columns must match. `Uploads are not enabled.` means the server has no uploads database set.

```sh
mb upload replace <id> [flags]
```

| Argument or flag | Description                                   |
| ---------------- | --------------------------------------------- |
| `<id>`           | Target table id.                              |
| `--file <value>` | Required. Path to the CSV/TSV file to upload. |

Examples:

```sh
mb upload replace 42 --file rows.csv
mb upload replace 42 --file rows.csv --json
```
