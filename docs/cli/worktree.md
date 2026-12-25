---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb worktree"
summary: "Manage remote-sync worktrees, copies of the synced content each on its own branch."
---

# mb worktree

Manage remote-sync worktrees, copies of the synced content each on its own branch.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `remoteSyncWorktrees` (v66+, token remote_sync).

Agent skills:

- `mb skills get git-sync`: working on a branch in a worktree

## mb worktree list

List remote-sync worktrees.

Lists the worktrees other than the main app, ordered by branch, each with the users who checked it out (`--full` adds its creator). Admins only. Worktrees need `remoteSyncWorktrees` (v66+, token remote_sync); a server without it has none and refuses the command.

```sh
mb worktree list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb worktree list
mb worktree list --json
```

## mb worktree get

Get a remote-sync worktree by id.

Shows the worktree\'s branch, its creator and the users who checked it out. Admins only. The main app\'s own row is a worktree too, with `is_default` true. Needs `remoteSyncWorktrees` (v66+, token remote_sync).

```sh
mb worktree get <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Worktree id. |

Examples:

```sh
mb worktree get 2
mb worktree get 2 --json
```

## mb worktree create

Create a remote-sync worktree for a branch.

Creates a worktree that tracks a branch the repository already has; `mb git-sync create-branch` makes one. The worktree starts empty: run `mb git-sync import --worktree <id>` to pull the branch\'s content into it. Admins only, on a server whose remote is set up. Needs `remoteSyncWorktrees` (v66+, token remote_sync).

```sh
mb worktree create [flags]
```

| Flag                   | Description                                                            |
| ---------------------- | ---------------------------------------------------------------------- |
| `-b, --branch <value>` | Required. Branch the worktree tracks; it must exist in the repository. |

Examples:

```sh
mb worktree create --branch feat/dashboards
mb worktree create -b feat/x --json
```

## mb worktree delete

Delete a remote-sync worktree by id.

Deletes the worktree with its content; changes not exported from it are lost. The users who checked it out work in the main app from then on. The main app cannot be deleted. Admins only. Needs `remoteSyncWorktrees` (v66+, token remote_sync).

```sh
mb worktree delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Worktree id.       |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb worktree delete 2 --yes
mb worktree delete 2
```

## mb worktree checkout

Choose the worktree you work in when a request names none.

Checks the worktree out for you on the server, as checking it out in Metabase does, so your requests that name no worktree, from the CLI and the browser alike, work in it; `main` returns you to the main app. It leaves the profile alone: `--worktree` and `MB_WORKTREE_ID` still choose for one run, and a worktree stored with `mb auth login --worktree` is sent on every request of that profile. Admins only. Needs `remoteSyncWorktrees` (v66+, token remote_sync).

```sh
mb worktree checkout <target> [flags]
```

| Argument   | Description           |
| ---------- | --------------------- |
| `<target>` | Worktree id, or main. |

Examples:

```sh
mb worktree checkout 2
mb worktree checkout main
```
