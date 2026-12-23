---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb workspace"
summary: "Manage workspaces."
---

# mb workspace

Manage workspaces.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `workspaces` (v66+, token workspaces).

## mb workspace list

List workspaces.

Lists every workspace with its databases and each one\'s provisioning status (`unprovisioned`, `provisioning`, `provisioned`, `deprovisioning`, `teardown_failed` or `never_started`). Admins only.

```sh
mb workspace list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb workspace list
mb workspace list --json
```

## mb workspace get

Get a workspace by id.

```sh
mb workspace get <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Workspace id. |

Examples:

```sh
mb workspace get 1
mb workspace get 1 --json
```

## mb workspace delete

Delete a workspace by id.

Tears down each database\'s warehouse isolation, then deletes the workspace. When a teardown fails, the workspace is kept with the databases that failed, so the delete can be run again. `--force` deletes the databases whose teardown failed without tearing them down, and the server logs what the warehouse may still hold of them; use it only when the warehouse is gone for good. The other databases are torn down as without it.

```sh
mb workspace delete <id> [flags]
```

| Argument or flag | Description                                                           |
| ---------------- | --------------------------------------------------------------------- |
| `<id>`           | Workspace id.                                                         |
| `--yes`          | Skip confirmation.                                                    |
| `--force`        | Delete the databases whose teardown failed without tearing them down. |

Examples:

```sh
mb workspace delete 3 --yes
mb workspace delete 3
mb workspace delete 3 --yes --force
```

## mb workspace current

Show the workspace loaded on this instance.

The workspace this instance is: `databases`, each database with a workspace schema (`database_id`) and that `schema`. An instance that is not a workspace, such as one that only manages workspaces, has none loaded. Admins only.

```sh
mb workspace current [flags]
```

Examples:

```sh
mb workspace current
mb workspace current --json
```
