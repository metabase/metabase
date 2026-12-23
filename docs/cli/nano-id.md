---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb nano-id"
summary: "Mint random NanoIDs, the entity IDs of Metabase content."
---

# mb nano-id

Mint random NanoIDs, the entity IDs of Metabase content.

For the values that must be an entity ID: the `entity_id` of a serialized file written by hand, such as a data app\'s question or action.

```sh
mb nano-id [flags]
```

| Flag              | Description                                         |
| ----------------- | --------------------------------------------------- |
| `--count <value>` | How many NanoIDs to mint (max 10000). Default: `1`. |

Takes the [output](start.md#output-flags) flags.

Agent skills:

- `mb skills get data-app-data`: the entity IDs of a data app\'s questions and actions

Examples:

```sh
mb nano-id
mb nano-id --count 5
mb nano-id --count 5 --json
```
