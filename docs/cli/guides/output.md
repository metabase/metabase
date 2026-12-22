---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "Read and page through output"
summary: "How list and get commands print what they find, how to narrow it, cap it, and read the rest, and what a command shows while it waits."
---

# Read and page through output

A `list` or `get` command prints a short form of what it finds: text on a terminal, and JSON everywhere else. The output flags (`--format`, `--json`, `--full`, `--fields` and `--max-bytes`) change what it prints, and the list flags (`--limit` and `--offset`) choose the part of a list that it prints.

## Choose the format

To get JSON on a terminal, pass `--json`. To get text in a script, pass `--format text`.

```sh
mb card list --json
mb card get <card-id> --format text
```

## Choose the fields

By default, a command prints a compact form of each item. Pass `--full` to get every field, or `--fields` to get the fields you name. You can't use both.

```sh
mb card get <card-id> --full
mb card list --fields id,name,collection_id
```

On a list, the paths you give `--fields` start at each item in `data`. On a single item, they start at the item.

## Cap the output

`--max-bytes` limits how much a command prints. `--max-bytes 0` removes the limit. What happens at the limit depends on the command:

- A list drops items from its end. JSON output sets `truncated`, and text output says so on stderr.
- A command that reads one item fails with exit code `2`. Narrow it with `--fields`, or raise the limit.
- A write, any command that creates, changes, archives, deletes, runs or sends something on the server, has already landed when it prints, so it exits `0`. Its JSON keeps the fields that fit and names the others in `truncated.omitted`; read them back with `get`, and don't send the write again. A `--fields` path the answer lacks prints the default fields instead, with a warning. A run or git-sync task that ended failed still exits `1` with its failure, and says the result wasn't printed.

## Page through a list

Every `list` command answers with the same envelope:

```json
{
  "returned": 2,
  "offset": 0,
  "limit": 2,
  "total": 42,
  "has_more": true,
  "next_offset": 2,
  "data": [
    { "id": 1, "name": "Orders" },
    { "id": 2, "name": "People" }
  ]
}
```

| Field         | Meaning                                                                                            |
| ------------- | -------------------------------------------------------------------------------------------------- |
| `data`        | The items in this window.                                                                          |
| `returned`    | How many items are in `data`.                                                                      |
| `offset`      | Where the window starts.                                                                           |
| `limit`       | The limit of the window. Left out when there is none.                                              |
| `total`       | How many items there are, or `null` when the command can't tell without reading them all.          |
| `has_more`    | Whether more items remain.                                                                         |
| `next_offset` | The `--offset` of the next window, or `null` when there is nothing to resume from.                 |
| `truncated`   | Set when `--max-bytes` dropped items. Its `bytes` is the size that the full answer would have had. |

To read a whole list, pass each `next_offset` back as `--offset` until it's `null`:

```sh
offset=0
while [ "$offset" != "null" ]; do
  page=$(mb card list --limit 50 --offset "$offset" --fields id,name --json) || break
  printf '%s\n' "$page" | jq -c '.data[]'
  offset=$(printf '%s\n' "$page" | jq -r '.next_offset')
done
if [ "$(printf '%s\n' "$page" | jq -r '.has_more')" != "false" ]; then
  echo "The list is incomplete." >&2
fi
```

Pass the answer to `jq` with `printf`: in some shells, `echo` changes the `\n` and `\\` in a JSON string, and `jq` then refuses it.

The list is complete when `has_more` is `false`. Don't stop on a count: `total` can be `null`, and it can be different from the number of items that you can read.

If no item fits in the `--max-bytes` limit, `data` is empty, `has_more` is `true`, and `next_offset` is `null`. Narrow the items with `--fields`, or raise the limit.

## Tell a slow command from a hung one

Some commands that wait on the server draw one line on stderr while they wait: a spinner, what it waits for, how long it has waited, and the state the server last reported, such as a git-sync task's percentage. [`mb lint`](../lint.md#mb-lint) draws it, and so do [`mb ci run`](../ci.md#mb-ci-run) while it reads the lint report, [`mb transform run`](../transform.md#mb-transform-run) with `--wait` or `--sync`, [`mb db sync-schema`](../db.md#mb-db-sync-schema) with `--wait`, [`mb git-sync wait`](../git-sync.md#mb-git-sync-wait), and [`mb git-sync import`](../git-sync.md#mb-git-sync-import), [`export`](../git-sync.md#mb-git-sync-export) and [`stash`](../git-sync.md#mb-git-sync-stash) unless you pass `--no-wait`.

The line is erased before anything else is written, and when the command ends, fails or is interrupted. It's drawn only when the output is text, stderr is a terminal and `TERM` isn't `dumb`. JSON output draws nothing, so what a program reads doesn't change. Output is JSON with `--json` or `--format json`, and when stdout isn't a terminal and you don't pass `--format text`.
