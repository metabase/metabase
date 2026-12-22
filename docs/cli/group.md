---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb group"
summary: "Manage permission groups (user groups)."
---

# mb group

Manage permission groups (user groups).

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

## mb group list

List permission groups.

Lists every group with its member count. A built-in group, such as All Users or Administrators, has a `magic_group_type`. Needs an admin, the settings application permission, or a group manager, who sees only the groups they manage. A group\'s id is the key it is listed under in the data permissions graph.

```sh
mb group list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb group list
mb group list --json
```

## mb group create

Create a permission group.

Pass `--name`, or a JSON body with exactly a `name` key. A body piped on stdin is not read while the flag is given. The name may not be blank. The group starts with no members, and on each database with data permissions based on the All Users group\'s. Admins only.

```sh
mb group create [flags]
```

| Flag             | Description     |
| ---------------- | --------------- |
| `--name <value>` | The group name. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb group create --name "Analysts"
mb group create --body '{"name":"Analysts"}'
```

## mb group update

Rename a permission group.

Pass `--name`, or a JSON body with exactly a `name` key. A built-in group, one with a `magic_group_type`, cannot be renamed. Needs an admin or, with advanced permissions, a manager of the group.

```sh
mb group update <id> [flags]
```

| Argument or flag | Description     |
| ---------------- | --------------- |
| `<id>`           | Group id.       |
| `--name <value>` | The group name. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb group update 3 --name "Data analysts"
mb group update 3 --file group.json
```

## mb group delete

Delete a permission group by id.

Deletes the group with its memberships and permissions; its members keep their other groups. A built-in group, one with a `magic_group_type`, cannot be deleted. Needs an admin or, with advanced permissions, a manager of the group. A server with `groupDeleteChecksId` (v66+) answers 404 for an id that names no group; an older one doesn\'t check, so a missing id is reported deleted.

```sh
mb group delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Group id.          |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb group delete 3 --yes
mb group delete 3
```
