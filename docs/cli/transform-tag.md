---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb transform-tag"
summary: "Manage Metabase transform tags."
---

# mb transform-tag

Manage Metabase transform tags.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `transforms` (v59+).

Agent skills:

- `mb skills get transform`: tags that drive job schedules

A transform or a job names its tags by id in its `tag_ids` field. The four built-in tags, `hourly`, `daily`, `weekly` and `monthly`, drive the four built-in jobs. There\'s no command to get one tag by id: read it from `mb transform-tag list`.

To set a transform\'s or a job\'s tags, see [`mb transform update`](transform.md#mb-transform-update) and [`mb transform-job update`](transform-job.md#mb-transform-job-update).

## mb transform-tag list

List transform tags.

```sh
mb transform-tag list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb transform-tag list
mb transform-tag list --json
```

## mb transform-tag create

Create a transform tag.

```sh
mb transform-tag create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb transform-tag create --body '{"name":"nightly"}'
mb transform-tag create --file tag.json
echo '{"name":"nightly"}' | mb transform-tag create
```

## mb transform-tag update

Update a transform tag by id.

```sh
mb transform-tag update <id> [flags]
```

| Argument | Description       |
| -------- | ----------------- |
| `<id>`   | Transform tag id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb transform-tag update 5 --body '{"name":"renamed"}'
mb transform-tag update 5 --file tag.json
echo '{"name":"renamed"}' | mb transform-tag update 5
```

## mb transform-tag delete

Delete a transform tag by id.

```sh
mb transform-tag delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Transform tag id.  |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb transform-tag delete 5 --yes
mb transform-tag delete 5
```
