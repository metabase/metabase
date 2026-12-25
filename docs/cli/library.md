---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb library"
summary: "Curate the Metabase Library — publish trusted tables to its Data collection."
---

# mb library

Curate the Metabase Library — publish trusted tables to its Data collection.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `library` (v59+, token library).

Agent skills:

- `mb skills get core`: publish tables to the Library
- `mb skills get data-workflow`: which tables are worth publishing

Only admins and data analysts can curate the Library: Curate permission on a collection isn\'t enough to publish tables. To see which tables are published, run `mb table list --published-only`.

## The Library holds trusted tables and metrics

The Library is a governed subtree of collections under a `library` root. Its `library-data` collection, \"Data\", holds published tables, and its `library-metrics` collection, \"Metrics\", holds official metrics.

## mb library get

Show the Library and the ids of its collections (Data, Metrics, …).

Reads the Library root and its child collections. Use the `library-data` child\'s id as the target for publishing tables (or just run `mb library publish`, which resolves it for you). Fails when the Library hasn\'t been created yet.

```sh
mb library get [flags]
```

Examples:

```sh
mb library get
mb library get --json
```

## mb library create

Create the Library and its collections (Data, Metrics, …); idempotent.

Creates the Library subtree if it doesn\'t exist and returns it; a no-op that returns the existing Library when it\'s already there. Only admins and data analysts can curate the Library.

```sh
mb library create [flags]
```

Examples:

```sh
mb library create
mb library create --json
```

## mb library publish

Publish tables (and their upstream dependencies) to the Library Data collection.

Sets each selected table and every upstream table it depends on into the Library Data collection, so they appear first in data pickers and rank up in search. The Library Data collection is resolved automatically (and the Library is created if it doesn\'t exist yet). Select with \--table-ids, \--db-ids, or \--schemas (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public); the filters are combined. On a server with `remoteSyncFlagsAnyCollection` (up to v65, token remote_sync), publishing does not add the Library to the git-sync scope: on an instance with remote sync configured, run `mb git-sync add-collection <library-id>` with the Library root\'s id, so exports carry the published tables\' metadata and the rest of the Library. A newer server always syncs the Library.

The selection is every table that any filter names.

When remote sync is set up and the Library is outside its scope, the command warns with the `mb git-sync add-collection` command to run, if your credential can read the remote\'s URL.

```sh
mb library publish [flags]
```

| Flag                  | Description                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------------- |
| `--table-ids <value>` | Comma-separated table ids.                                                                                     |
| `--db-ids <value>`    | Comma-separated database ids.                                                                                  |
| `--schemas <value>`   | Comma-separated schema ids, each \"&lt;db-id>:&lt;schema>\" (e.g. 1:public; 1: for the tables with no schema). |

Examples:

```sh
mb library publish --table-ids 1,2,3
mb library publish --db-ids 1 --json
mb library publish --schemas 1:public,1:analytics
```

## mb library unpublish

Unpublish tables (and their downstream dependents) from the Library.

Clears the Library collection for each selected table and recursively for every downstream table that depends on it. Select with \--table-ids, \--db-ids, or \--schemas (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public); the filters are combined.

The selection is every table that any filter names.

```sh
mb library unpublish [flags]
```

| Flag                  | Description                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------------- |
| `--table-ids <value>` | Comma-separated table ids.                                                                                     |
| `--db-ids <value>`    | Comma-separated database ids.                                                                                  |
| `--schemas <value>`   | Comma-separated schema ids, each \"&lt;db-id>:&lt;schema>\" (e.g. 1:public; 1: for the tables with no schema). |

Examples:

```sh
mb library unpublish --table-ids 1,2,3
mb library unpublish --db-ids 1 --json
mb library unpublish --schemas 1:public,1:analytics
```
