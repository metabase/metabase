---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb transform-index"
summary: "Inspect the indexes on a transform's output table."
---

# mb transform-index

Inspect the indexes on a transform\'s output table.

## mb transform-index list

List the indexes on a transform\'s output table.

Each entry is an index the warehouse holds, a Metabase-managed index request, or both: `metabase_managed` and `present_in_warehouse` tell which. A managed entry carries its `request`, whose `status` says where the build stands; Metabase builds a requested index when it next writes the output table.

```sh
mb transform-index list [flags]
```

| Flag                     | Description                                                |
| ------------------------ | ---------------------------------------------------------- |
| `--transform-id <value>` | Required. Transform whose output table\'s indexes to list. |

Takes the [output](start.md#output-flags), [list](start.md#list-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `transformIndexes` (v64+).

Examples:

```sh
mb transform-index list --transform-id 1
mb transform-index list --transform-id 1 --json
```
