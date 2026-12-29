---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb snippet"
summary: "Manage native query snippets."
---

# mb snippet

Manage native query snippets.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get native-sql`: include a snippet in a native query

A native query includes a snippet by name, as `{% raw %}{{snippet: Name}}{% endraw %}`.

## A snippet is reusable SQL text

A snippet is a named, reusable piece of native (SQL) query text.

## mb snippet list

List native query snippets.

```sh
mb snippet list [flags]
```

| Flag         | Description                                    |
| ------------ | ---------------------------------------------- |
| `--archived` | Show archived snippets instead of active ones. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb snippet list
mb snippet list --json
mb snippet list --archived --json
```

## mb snippet get

Get a native query snippet by id.

```sh
mb snippet get <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Snippet id. |

Examples:

```sh
mb snippet get 1
mb snippet get 1 --json
```

## mb snippet create

Create a native query snippet from a JSON spec.

The JSON body needs `name` and `content`, the SQL text; `description` and `collection_id` are optional.

```sh
mb snippet create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat snippet.json | mb snippet create
mb snippet create --file snippet.json
mb snippet create --body '{"name":"active","content":"WHERE active = true"}'
```

## mb snippet update

Update a native query snippet by id.

Patches only the fields you send: any of `name`, `content`, `description`, `collection_id` and `archived`.

```sh
mb snippet update <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Snippet id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb snippet update 1
mb snippet update 1 --file patch.json
mb snippet update 1 --body '{"name":"renamed"}'
mb snippet update 1 --body '{"archived":true}'
```

## mb snippet archive

Archive (soft-delete) a native query snippet by id.

Sets `archived: true`. `snippet list --archived` lists the snippet, and `mb snippet update <id> --body '{"archived":false}'` restores it.

```sh
mb snippet archive <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Snippet id. |

Examples:

```sh
mb snippet archive 1
mb snippet archive 1 --json
```
