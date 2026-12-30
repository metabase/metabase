---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb git-sync"
summary: "Sync Metabase content with a git remote."
---

# mb git-sync

Sync Metabase content with a git remote.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `remoteSync` (token remote_sync).

Agent skills:

- `mb skills get git-sync`: import/export round-trip and dirty checks
- `mb skills get serialization`: lint a branch\'s files before an import

Only admins can run these commands: the server refuses anyone else (exit 1). The tracked branch is a setting only admins see, so a command that needs it refuses first (exit 2) when it can\'t read one.

## Import and export use the tracked branch

[mb git-sync import](#mb-git-sync-import), [mb git-sync export](#mb-git-sync-export) and [mb git-sync export-preflight](#mb-git-sync-export-preflight) work by default on the branch that git-sync tracks: a setting that the server\'s environment can also set. `import --branch` imports the branch you name instead, and once that import succeeds, git-sync tracks that branch. Only a server with `remoteSyncBranchGuard` (v63+) needs a tracked branch for an export, and only one with `remoteSyncImportRequiresBranchAssertion` (v63 only) for an import. Elsewhere `import` goes through, and `export` writes to the branch the server tracks.

## Import, export and stash wait for their task

[mb git-sync import](#mb-git-sync-import), [mb git-sync export](#mb-git-sync-export) and [mb git-sync stash](#mb-git-sync-stash) start a task on the server and wait for it to end, as [mb git-sync wait](#mb-git-sync-wait) does. A wait polls at once, then after `--interval`, and doubles the delay after each poll, up to 30000 ms.

## mb git-sync status

Show current git-sync state.

Refused (exit 2) on a server without the `remote_sync` token feature, where the sync scope would read as empty.

Shows whether a remote is set up, the sync type (`read-only` or `read-write`), the tracked branch, the dirty flag, the most recent task (`null` when none has run) and the collections marked for sync.

```sh
mb git-sync status [flags]
```

Examples:

```sh
mb git-sync status
mb git-sync status --json
```

## mb git-sync is-dirty

Check whether Metabase has unsynced local changes.

```sh
mb git-sync is-dirty [flags]
```

Examples:

```sh
mb git-sync is-dirty
mb git-sync is-dirty --json
```

## mb git-sync has-remote-changes

Check whether the remote branch has unimported changes.

Compares the latest version on the remote branch with the version Metabase last synced, by an import or an export. The server may respond from a short-lived cache, and `cached` says when it did.

```sh
mb git-sync has-remote-changes [flags]
```

| Flag              | Description                                                                                                                     |
| ----------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| `--force-refresh` | Bypass the server\'s cache and re-check the remote, where the server has `remoteSyncChangesCache` (v59-v65, token remote_sync). |

Also needs `remoteSyncRemoteChanges` (v59+, token remote_sync).

Examples:

```sh
mb git-sync has-remote-changes
mb git-sync has-remote-changes --force-refresh --json
```

## mb git-sync dirty

List objects with unsynced local changes.

```sh
mb git-sync dirty [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb git-sync dirty
mb git-sync dirty --json
```

## mb git-sync current-task

Get the most recent git-sync task (or idle if none).

Returns `{ "status": "idle" }` when no task has ever run.

```sh
mb git-sync current-task [flags]
```

Examples:

```sh
mb git-sync current-task
mb git-sync current-task --json
```

## mb git-sync cancel-task

Cancel the running git-sync task.

The server refuses with 400 when no task is running.

```sh
mb git-sync cancel-task [flags]
```

Examples:

```sh
mb git-sync cancel-task
mb git-sync cancel-task --json
```

## mb git-sync wait

Poll the current git-sync task until it reaches a terminal status.

Returns `{ "status": "idle" }` at once when no task has ever run, and the most recent task when it has already ended. Exits 0 when the task ends `successful` or `cancelled`, and 1 when it ends `errored`, `timed-out` or `conflict`.

```sh
mb git-sync wait [flags]
```

| Flag                 | Description                                                                       |
| -------------------- | --------------------------------------------------------------------------------- |
| `--timeout <value>`  | Polling timeout in ms. Default: `600000`.                                         |
| `--interval <value>` | First polling interval in ms; the delay doubles after each poll. Default: `2000`. |

Examples:

```sh
mb git-sync wait
mb git-sync wait --timeout 300000 --json
```

## mb git-sync import

Import content from the configured git remote into Metabase.

A plain import refuses while Metabase holds un-pushed changes; \--force discards them, \--merge keeps them and folds the remote\'s changes in by a three-way merge. `--merge` is refused (exit 2) on a server without `remoteSyncMerge` (v63+, token remote_sync), which would run a plain import instead. A merge ends the task in `conflict`, leaving local content untouched, when entities changed on both sides, and on a server with `remoteSyncMergeNeedsBase` (v63-v65, token remote_sync) when there is no merge base: the remote history was rewritten, or the instance has never synced. A newer server merges those against an empty base, so an entity deleted on either side comes back. A task that ends in `conflict` may make the server count the remote commit it saw as synced, so a retry, \--merge included, may no longer see the remote\'s changes. Never answer a conflict with a retry: keep the remote\'s side with `import --force`, Metabase\'s with `export --force`, or both through a reviewed PR from a new branch (`mb skills get git-sync`, \"After a conflict task\"). On a server with `remoteSyncImportRequiresBranchAssertion` (v63 only), an import is refused (exit 2), with or without \--branch, when no branch is tracked or the caller can\'t read the setting. The command waits for its task and exits as `mb git-sync wait` does; \--no-wait returns once the task starts.

```sh
mb git-sync import [flags]
```

| Flag                   | Description                                                                                                                     |
| ---------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| `-b, --branch <value>` | Branch to import from, which git-sync tracks once the import succeeds. Defaults to the branch git-sync tracks; can\'t be blank. |
| `--force`              | Discard the changes Metabase hasn\'t exported. They\'re lost.                                                                   |
| `--merge`              | Keep the changes Metabase hasn\'t exported, and merge the remote\'s changes in. Can\'t be used with `--force`.                  |
| `--wait, --no-wait`    | Poll the task until it ends. Default: `true`.                                                                                   |
| `--timeout <value>`    | Polling timeout in ms (used with \--wait). Default: `600000`.                                                                   |
| `--interval <value>`   | Polling interval in ms (used with \--wait). Default: `2000`.                                                                    |

Examples:

```sh
mb git-sync import
mb git-sync import --branch main --json
mb git-sync import --force --no-wait
mb git-sync import --merge
```

## mb git-sync export

Export Metabase changes back to the configured git remote.

The export targets the branch git-sync tracks. On a server with `remoteSyncBranchGuard` (v63+), `--branch` defaults to it and must name it (the server answers 409 for any other branch), and an export without `--branch` is refused (exit 2) when no branch is tracked or the caller can\'t read the setting. Older servers export to the branch `--branch` names and switch git-sync to it, refusing with 400 when that branch\'s tip is not the last synced commit unless \--force is given. With `--branch`, every server\'s export is refused (exit 2) when the caller can\'t read the setting. To push to a new branch that starts at the last synced commit and track it, run `git-sync create-branch` then `export` on a server with `remoteSyncCreateBranchSwitchesBranch` (up to v65, token remote_sync), and `git-sync stash --new-branch` instead on a newer one; a `--branch` missing from the remote is refused (exit 2) before the export with a pointer to both. When the remote has moved past the last sync, a plain export ends in a `conflict` task on a server with `remoteSyncMerge` (v63+, token remote_sync) and is refused with 400 on older servers. \--merge folds the remote\'s changes in by a three-way merge (entities changed on both sides still end in `conflict`), \--force overwrites them. `--merge` is refused (exit 2) on a server without `remoteSyncMerge` (v63+, token remote_sync), which would run a plain export instead. `git-sync export-preflight` previews which applies. A task that ends in `conflict` may make the server count the remote commit it saw as synced, so a retry, \--merge included, may no longer see the remote\'s changes. Never answer a conflict with a retry: keep the remote\'s side with `import --force`, Metabase\'s with `export --force`, or both through a reviewed PR from a new branch (`mb skills get git-sync`, \"After a conflict task\"). The command waits for its task and exits as `mb git-sync wait` does; \--no-wait returns once the task starts.

The output\'s `branch` names the target, or is `null` when an older server exported to the branch it tracks.

```sh
mb git-sync export [flags]
```

| Flag                    | Description                                                                                                                                                                                        |
| ----------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `-b, --branch <value>`  | Branch to export to. Defaults to the branch git-sync tracks, which it must be on v63+ servers; can\'t be blank.                                                                                    |
| `-m, --message <value>` | Commit message.                                                                                                                                                                                    |
| `--force`               | Force-push, overwriting the remote\'s changes.                                                                                                                                                     |
| `--merge`               | When the remote has moved on, merge its changes in instead of ending in `conflict`. Entities changed on both sides still end in `conflict`, and nothing is written. Can\'t be used with `--force`. |
| `--wait, --no-wait`     | Poll the task until it ends. Default: `true`.                                                                                                                                                      |
| `--timeout <value>`     | Polling timeout in ms (used with \--wait). Default: `600000`.                                                                                                                                      |
| `--interval <value>`    | Polling interval in ms (used with \--wait). Default: `2000`.                                                                                                                                       |

Examples:

```sh
mb git-sync export -m "update dashboards"
mb git-sync export --merge -m "update dashboards"
mb git-sync export --branch main --json
mb git-sync export --no-wait
```

## mb git-sync export-preflight

Preview what an export would do against the live remote branch, without writing.

Compares the current Metabase content with the remote branch. `has_changes` says whether the remote has advanced past the last synced version (on servers that count a task that ended in `conflict` as synced, false after one), `clean` whether a three-way merge would apply without conflicts, `conflicts` names the entities that would conflict, `summary` counts the remote changes a merge would fold in, `force_push_casualties` names the remote content a force push would discard, and `reason` is `history-rewritten` when the remote was force-pushed or rebased so no merge base exists. On an instance that has never synced, a server with `remoteSyncMergeNeedsBase` (v63-v65, token remote_sync) answers `has_changes` false and no casualties, although a forced export then replaces the remote\'s managed directories wholesale, and a newer one compares against an empty base, so everything the remote holds counts as its change. With no merge base, such an older server can only force-push, while a newer one merges against an empty base, which brings back what either side deleted. The branch must be the one git-sync tracks; the server answers 409 otherwise. Without \--branch, the preflight is refused (exit 2), before it contacts the remote, when no branch is tracked or the caller can\'t read the setting.

`reason` is `null` unless the history was rewritten.

When `has_changes` is `true` and `reason` is `null`: if `clean` is `true`, run `export --merge`; if it\'s `false`, push to a new branch as [mb git-sync export](#mb-git-sync-export) describes, and open a PR into the old branch.

After a task that ended in `conflict`, don\'t export on this answer: the remote\'s changes aren\'t in Metabase, and an export, `--merge` included, doesn\'t bring them in. Keep one side, or both through a PR, as [mb git-sync import](#mb-git-sync-import) describes.

```sh
mb git-sync export-preflight [flags]
```

| Flag                   | Description                                                                                                           |
| ---------------------- | --------------------------------------------------------------------------------------------------------------------- |
| `-b, --branch <value>` | Branch to preview against. Defaults to the branch git-sync tracks, which it must be (409 otherwise); can\'t be blank. |

Also needs `remoteSyncExportPreflight` (v63+, token remote_sync).

Examples:

```sh
mb git-sync export-preflight
mb git-sync export-preflight --branch main --json
```

## mb git-sync stash

Export current Metabase state to a new branch on the git remote.

The server refuses it unless the sync type is `read-write`. The command waits for its task and exits as `mb git-sync wait` does; \--no-wait returns once the task starts.

Creates the branch, exports Metabase\'s current state to it, and switches git-sync to it.

```sh
mb git-sync stash [flags]
```

| Flag                    | Description                                                   |
| ----------------------- | ------------------------------------------------------------- |
| `--new-branch <value>`  | Required. Branch to create and export to.                     |
| `-m, --message <value>` | Commit message. Default: `Stashed from mb CLI`.               |
| `--wait, --no-wait`     | Poll the task until it ends. Default: `true`.                 |
| `--timeout <value>`     | Polling timeout in ms (used with \--wait). Default: `600000`. |
| `--interval <value>`    | Polling interval in ms (used with \--wait). Default: `2000`.  |

Examples:

```sh
mb git-sync stash --new-branch wip
mb git-sync stash --new-branch wip -m "work in progress" --json
```

## mb git-sync branches

List branches on the configured git remote.

```sh
mb git-sync branches [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb git-sync branches
mb git-sync branches --json
```

## mb git-sync create-branch

Create a new branch on the git remote, without exporting to it.

A server with `remoteSyncCreateBranchSwitchesBranch` (up to v65, token remote_sync) starts the branch at the last synced commit (the tracked branch\'s tip when nothing has synced yet) and switches git-sync to it, so `create-branch` then `git-sync export` moves unpushed work onto a new branch there; `git-sync stash --new-branch` would start it at the tracked branch\'s tip, and its export is refused, or ends in `conflict`, once the remote has moved past the last sync. A newer server starts it at the tip of the branch the main app tracks and keeps tracking that branch; there `git-sync stash --new-branch` moves the work, starting the branch at the last synced commit. `tracked` in the result says whether git-sync switched.

Creating the branch exports nothing.

```sh
mb git-sync create-branch <name> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<name>` | Branch name. |

Examples:

```sh
mb git-sync create-branch feat/dashboards
mb git-sync create-branch feat/x --json
```

## mb git-sync add-collection

Mark a collection as git-synced; cascades to descendants by location prefix.

A server with `remoteSyncFlagsTopLevelOnly` (v66+, token remote_sync) takes only a top-level collection that isn\'t personal, and refuses any other with 400. Every server refuses a toggle while the sync type is `read-only`, the default: switch first with `mb setting set remote-sync-type '"read-write"'`. A server with `gitSyncSettingNames` (v67+) names that setting `git-sync-type`.

Returns `{ success, task_id? }`, with `task_id` only when the change starts a follow-up task on the server.

```sh
mb git-sync add-collection <id> [flags]
```

| Argument | Description                       |
| -------- | --------------------------------- |
| `<id>`   | Collection id (positive integer). |

Examples:

```sh
mb git-sync add-collection 12
mb git-sync add-collection 12 --json --profile prod
```

## mb git-sync remove-collection

Unmark a collection as git-synced; cascades to descendants by location prefix.

A server with `remoteSyncFlagsTopLevelOnly` (v66+, token remote_sync) takes only a top-level collection that isn\'t personal, and always syncs the Library: either refusal is a 400. Every server refuses a toggle while the sync type is `read-only`.

Like `add-collection`, it returns `{ success, task_id? }`.

```sh
mb git-sync remove-collection <id> [flags]
```

| Argument | Description                       |
| -------- | --------------------------------- |
| `<id>`   | Collection id (positive integer). |

Examples:

```sh
mb git-sync remove-collection 12
mb git-sync remove-collection 12 --json --profile prod
```
