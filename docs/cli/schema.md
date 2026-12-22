---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb schema"
summary: "Print the schema of a command's JSON body or output."
---

# mb schema

Print the schema of a command\'s JSON body or output.

Names another command and prints the JSON Schema of the JSON body it accepts, or with \--output of the JSON it prints. A body field only some servers take says in its description the feature it needs, as `needs fieldDataSensitivity (v64+)`. Those notes are judged against the server the profile last probed, read from its cache with no request: `this server lacks it` follows a field that server lacks the feature for, which the client refuses there, `this server reads it differently` a value it would take as another, and `this server ignores it` a field it drops unread. A field holding an MBQL 5 query names `mb schema query`, which prints the MBQL 5 query schema that query, card, transform, segment, measure and data-action bodies are checked against. Exits 2 when the path names no command, or a group (the error lists its commands); when the command has no body schema, or with \--output no output schema; or with `--format text`.

The schema is JSON Schema (draft 2020-12), printed as JSON only. A command path resolves aliases as the command line does.

A defaulted body field isn\'t `required`. A schema that recurs across commands, such as a dashboard parameter, is declared once under `$defs`. A tuple keeps its arity (`minItems`, and `items: false` when it takes no more), and a rule that JSON Schema can\'t express is noted in the `description` as `refined: <message>`.

A note can name the values or the state it applies to: `needs tableDataLayerWithdrawal (up to v65) for null`, `needs dashboardSubscriptionFilters (token dashboard_subscription_filters) when non-empty`. A value that some servers take as something else reads `read differently under tableDataLayerTiers (v59+) for "gold", …`, and a field they drop unread reads `dropped by tableFromDefinition (v64+)`.

Without a cached probe for the server (the profile has none, or `--url` names another server), the notes have no verdict. Either way, the server decides what it accepts. An output schema has no feature notes.

`mb schema query` prints the MBQL 5 query schema, from a pinned `@metabase/representations` release with every id narrowed to a positive integer, as a bundle, `{ schema, defs }`, whose `$ref`s point into `defs` by file name (`id.yaml`, `ref.yaml`, …). To validate with Ajv (`ajv/dist/2020` with `strict: false`, and `ajv-formats`), call `addSchema(defs[name], name)` for each file and `addSchema(schema, "query.yaml")`, since the files refer back to it, then `compile(schema)`. [`mb query`](query.md) describes the check.

```sh
mb schema <command> [subcommand] [flags]
```

| Argument or flag | Description                                                    |
| ---------------- | -------------------------------------------------------------- |
| `<command>`      | The command, or the group holding it (card, query, …).         |
| `[subcommand]`   | The command within that group (create, get, …).                |
| `--url <value>`  | Metabase URL.                                                  |
| `--output`       | Print the schema of the command\'s output instead of its body. |

Takes the [format](start.md#format-flags) and [profile](start.md#profile-flags) flags.

Examples:

```sh
mb schema card create
mb schema dashboard get --output
mb schema query
```
