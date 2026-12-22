---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb serialization"
summary: "Check, tidy and convert serialized content."
---

# mb serialization

Check, tidy and convert serialized content.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get serialization`: which files to send, lint vs normalize

## mb serialization lint

Check serialized YAML files before they are imported.

Run from the root of the repository. Sends the entity files each `--folder` holds, at any depth outside `node_modules` folders, and each `--file`: the files whose paths match the patterns Metabase reports, such as `collections/**/*.yaml` and `data_apps/**/data_app.yaml`, never a dotfile, as Metabase skips those. Give at least one of the two. A `--folder` that holds no entity file, a `--file` that isn\'t one, and an entity file that is a symbolic link or lies under one are refused. Reports each problem in `results`, with its file, the rule it breaks and the cause in `detail` when there is one; `rules` describes the rules that were broken, and `summary` counts the errors, the warnings and the entity files checked. The errors are a file that doesn\'t read as an entity, an entity that doesn\'t match its model\'s schema (an unknown key, an `entity_id` that isn\'t a 21-character NanoID, an invalid query, a reference that isn\'t well formed), a reference to an entity that no file sent holds, and entities that depend on each other in a cycle; a reference to a database, table or field that no file sent holds is a warning. Send what the files refer to, or lint the whole repository with `--folder .`. An archive of over 100,000 entries or 1 GiB is refused. Exits 1 when `status` is `failed`, which only errors make it, after printing the report. Changes nothing. Requires an admin credential.

```sh
mb serialization lint [flags]
```

| Flag               | Description                                                                                    |
| ------------------ | ---------------------------------------------------------------------------------------------- |
| `--folder <value>` | Folder, from the root of the repository, whose entity files to send (`.` for all); repeatable. |
| `--file <value>`   | Entity file, from the root of the repository, to send; repeatable.                             |

Needs `serializationLint` (v66+, token serialization).

Examples:

```sh
mb serialization lint --folder .
mb serialization lint --folder collections --file databases/shop/shop.yaml --json
```

## mb serialization normalize

Rewrite serialized YAML files the way an export writes them.

Run from the root of the repository. Sends the entity files each `--folder` holds, at any depth outside `node_modules` folders, and each `--file`: the files whose paths match the patterns Metabase reports, such as `collections/**/*.yaml` and `data_apps/**/data_app.yaml`, never a dotfile, as Metabase skips those. Give at least one of the two. A `--folder` that holds no entity file, a `--file` that isn\'t one, and an entity file that is a symbolic link or lies under one are refused. Metabase answers each as an export writes it: decoded by its model\'s schema, which drops the keys the schema doesn\'t declare and normalizes queries, and without the values an export leaves out. The command writes over each entity file whose content changed, and no other file, and lists those in `rewritten`; nothing stays on the instance. When an entity file doesn\'t parse or doesn\'t match its model\'s schema (an unknown key, an `entity_id` that isn\'t a 21-character NanoID, an invalid query, a reference that isn\'t well formed), Metabase refuses them all: no file is rewritten, `reason` holds the cause, naming the file, and the command exits 1 after printing it. It doesn\'t check that what a file refers to exists, such as its collection, a database, table or field, or its `creator_id`. An entity an import skips, such as an HTTP action, comes back unchanged. Requires an admin credential.

```sh
mb serialization normalize [flags]
```

| Flag               | Description                                                                                    |
| ------------------ | ---------------------------------------------------------------------------------------------- |
| `--folder <value>` | Folder, from the root of the repository, whose entity files to send (`.` for all); repeatable. |
| `--file <value>`   | Entity file, from the root of the repository, to send; repeatable.                             |

Needs `serializationLint` (v66+, token serialization).

Examples:

```sh
mb serialization normalize --folder collections/sales
mb serialization normalize --folder collections --folder databases --json
```

## mb serialization external-query

Convert a query with ids to the form serialized files hold.

Reads an MBQL query with the instance\'s numeric ids, as `mb query` runs it, from \--body, \--file or stdin, and prints its external form as JSON: a database, table or field named by its path, and a card or other entity by its entity ID. A serialized question holds that form as its `dataset_query`. Requires an admin credential.

```sh
mb serialization external-query [flags]
```

Also takes the [body](start.md#body-flags) flags.

Needs `queryFormConversion` (v67+).

Agent skills:

- `mb skills get data-app-data`: writing a data app\'s question files

Examples:

```sh
mb serialization external-query --file query.json
cat query.json | mb serialization external-query
```

## mb serialization instance-query

Convert a query from a serialized file to one with the instance\'s ids.

Reads an MBQL query in the external form a serialized file holds, as JSON, from \--body, \--file or stdin, and prints it as JSON with the instance\'s numeric ids in place of paths and entity IDs, the form `mb query` runs. A reference that doesn\'t resolve on the instance is refused. Requires an admin credential.

```sh
mb serialization instance-query [flags]
```

Also takes the [body](start.md#body-flags) flags.

Needs `queryFormConversion` (v67+).

Examples:

```sh
mb serialization instance-query --file external-query.json
mb serialization instance-query --file external-query.json | mb query
```

## mb serialization import

Check serialized YAML files, import them, then lint the instance.

Run from the root of the repository. Sends the entity files each `--folder` holds, at any depth outside `node_modules` folders, and each `--file`: the files whose paths match the patterns Metabase reports, such as `collections/**/*.yaml` and `data_apps/**/data_app.yaml`, never a dotfile, as Metabase skips those. Give at least one of the two. A `--folder` that holds no entity file, a `--file` that isn\'t one, and an entity file that is a symbolic link or lies under one are refused. Sends the same files as `mb serialization lint`, in three steps. First it lints them, as `mb serialization lint` does, into `serialization_lint`, and stops on an error before anything is imported, with `imported` false. Then it imports them, which creates or overwrites each entity they hold. Then it reads the instance\'s lint report, as `mb lint` does, into `lint`. A warning in either report doesn\'t stop it.

A server without `lintReport` (v66+, token dependencies) skips the last step, leaves `lint` null and says why on stderr.

Exits 0 when every step passes. Exits 1 when the files fail the lint, when the import fails and when the instance\'s lint report fails; an import that fails after a lint with findings prints them to stderr first, and a lint report that can\'t be read after the import says `Imported.` on stderr first. A passed result over \--max-bytes exits 2, after the import. The instance\'s lint report can take minutes after a large import and gives up after 30 minutes with a timeout. Requires an admin credential.

```sh
mb serialization import [flags]
```

| Flag               | Description                                                                                    |
| ------------------ | ---------------------------------------------------------------------------------------------- |
| `--folder <value>` | Folder, from the root of the repository, whose entity files to send (`.` for all); repeatable. |
| `--file <value>`   | Entity file, from the root of the repository, to send; repeatable.                             |

Needs `serializationLint` (v66+, token serialization) and `lintReport` (v66+, token dependencies).

Examples:

```sh
mb serialization import --folder .
mb serialization import --folder collections --file databases/shop/shop.yaml --json
```
