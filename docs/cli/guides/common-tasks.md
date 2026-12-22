---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "Get common tasks done"
summary: "Short command sequences that log in from CI or to several instances, set up an AI agent to build content, save query results to a file, run a transform and its tests, sync content with git, and check a branch before merging."
---

# Get common tasks done

Each task is a short sequence of commands to run in a terminal or a CI job. Log in first as [Authenticate the CLI](https://www.metabase.com/docs/latest/installation-and-operation/metabase-cli#authenticate-the-cli) shows, or use an API key as [Log in from CI or to several instances](#log-in-from-ci-or-to-several-instances) shows. A placeholder such as `<card-id>` stands for a value you fill in, usually an id an earlier command prints. The linked pages hold each command's flags and what it needs from the server.

## Log in from CI or to several instances

In CI or on a machine without a browser, use an API key. An admin creates one with [`mb api-key create`](../api-key.md#mb-api-key-create) for the group whose permissions the key gets, using a group id that [`mb group list`](../group.md#mb-group-list) prints. The key is printed once, so store it in your CI system's secrets:

```sh
mb group list
mb api-key create --body '{"name":"ci","group_id":<group-id>}'
```

To use the key on the machine you create it on, add `--save-as-profile ci`, which stores it as the profile `ci` instead of printing it.

In a CI job, set `MB_URL` and `MB_API_KEY` ([connection flags](../start.md#connection-flags)), and every `mb` command uses them with no login. To store the key as a profile instead, log in with it as [Log in without a prompt](https://www.metabase.com/docs/latest/installation-and-operation/metabase-cli#log-in-without-a-prompt) shows.

A command uses the profile its `--profile` names, else the one `MB_PROFILE` names, else `default` ([profile flags](../start.md#profile-flags)). The CLI uses `MB_URL` and `MB_API_KEY` before a profile, so unset them before you use `--profile`.

## Set up an AI agent

Log in, then install the metabase-cli skill, as [Use the CLI with an AI agent](https://www.metabase.com/docs/latest/installation-and-operation/metabase-cli#use-the-cli-with-an-ai-agent) shows. The skill sends the agent to [`mb skills get core`](../skills.md#mb-skills-get) first, which covers flags, output, request bodies and every command group.

Dashboards, questions, transforms and their tests are built from JSON bodies that are long to write by hand, so ask the agent for them, such as a dashboard of this month's signups by plan. The agent reads the bundled skill for each task, such as `dashboard` for a dashboard's layout, filters and tabs. [`mb skills list`](../skills.md#mb-skills-list) lists the skills the server can use:

```sh
mb skills list
```

## Save query results to a file

To save a query's rows in a file, for a report or another program, write the query body to a file, such as `query.json` here with SQL in it, and run it with [`mb query`](../query.md) and `--export-format csv`. `json` and `xlsx` work the same way. [`mb db list`](../db.md#mb-db-list) prints the database's id:

```json
{"lib/type":"mbql/query","database":<database-id>,"stages":[{"lib/type":"mbql.stage/native","native":"SELECT * FROM orders"}]}
```

```sh
mb query --file query.json --export-format csv > orders.csv
```

To export a saved question, find it with [`mb search`](../search.md) and run it with [`mb card query`](../card.md#mb-card-query), using the id the search prints. A question saved in a dashboard shows up in the search only with `--include-dashboard-questions`. An export holds at most the server's download row limit:

```sh
mb search revenue --models card
mb card query <card-id> --export-format csv > revenue.csv
```

## Run a transform and its tests

Needs `transforms` (v59+).

To refresh a transform's table from a terminal or a scheduled CI job, run it with [`mb transform run`](../transform.md#mb-transform-run) and `--wait`, which waits for the run to end and exits 1 when it doesn't succeed. [`mb transform list`](../transform.md#mb-transform-list) prints the transform's id:

```sh
mb transform list
mb transform run <transform-id> --wait
```

Needs `transformTests` (v65+, token transforms-testing).

To check the transform's query against the fixtures and expectations of its data tests, run each with [`mb test run`](../test.md#mb-test-run), which exits 1 when the test doesn't pass. [`mb test list`](../test.md#mb-test-list) with `--id transform:<transform-id>` lists them; write a test's id from that list as `transform-test:<test-id>`:

```sh
mb test list --id transform:<transform-id>
mb test run --id transform-test:<test-id>
```

## Sync content with git

Needs `remoteSync` (token remote_sync).

An admin connects Metabase to a git repository and chooses the collections to sync before these commands work, and only admins can run them. Start with [`mb git-sync status`](../git-sync.md#mb-git-sync-status), which shows whether a repository is set up, the branch git-sync tracks, and whether Metabase holds changes it hasn't exported.

To bring Metabase up to date with the branch, run [`mb git-sync import`](../git-sync.md#mb-git-sync-import). It refuses while Metabase holds changes it hasn't exported, and `--force` discards them.

```sh
mb git-sync status
mb git-sync import
```

Needs `remoteSyncMerge` (v63+, token remote_sync).

To keep Metabase's unexported changes instead, add `--merge`: the import folds the branch's changes in with a three-way merge, and an item changed on both sides ends it in a conflict that changes nothing in Metabase. Don't answer a conflict with a retry: the `git-sync` skill (`mb skills get git-sync`) covers the choices.

Needs `remoteSyncExportPreflight` (v63+, token remote_sync).

Before every export, run [`mb git-sync export-preflight`](../git-sync.md#mb-git-sync-export-preflight) to see whether it would conflict with changes on the remote.

Needs `remoteSync` (token remote_sync).

To commit Metabase's changes to the branch, run [`mb git-sync export`](../git-sync.md#mb-git-sync-export). An export or a stash needs the sync type `read-write`, which `mb git-sync status` prints:

```sh
mb git-sync status
mb git-sync export -m "<message>"
```

Needs `remoteSyncMerge` (v63+, token remote_sync).

When the remote has moved past the last sync, a plain export ends in a conflict. Don't answer it with a retry: the `git-sync` skill covers the choices.

Needs `remoteSyncStashFromLastSync` (v66+, token remote_sync).

To put Metabase's changes on a new branch for review instead, run [`mb git-sync stash`](../git-sync.md#mb-git-sync-stash) with `--new-branch <branch>`. git-sync keeps tracking the branch it tracked before.

Needs `remoteSyncCreateBranchSwitchesBranch` (up to v65, token remote_sync).

To put Metabase's changes on a new branch for review instead, run [`mb git-sync create-branch`](../git-sync.md#mb-git-sync-create-branch) and then `mb git-sync export`. git-sync then tracks the new branch.

```sh
mb git-sync create-branch <branch>
mb git-sync export -m "<message>"
```

## Check a branch before merging

Needs `remoteSyncWorktrees` (v66+, token remote_sync) and `transformTests` (v65+, token transforms-testing).

[`mb ci run`](../ci.md#mb-ci-run) lints the Metabase instance and runs the tests of every transform, question and other item that the branch changed. It reads the branch's committed files, so run it in a checkout of the content repository on the branch. It tests on the instance, so the instance has to hold the branch's content: push the branch, load it into a worktree with [`mb worktree create`](../worktree.md#mb-worktree-create), which prints the worktree's id, and [`mb git-sync import`](../git-sync.md#mb-git-sync-import), then point `mb ci run` at that worktree. The worktree loads the branch as you pushed it, and `mb ci run` reads the commits in your checkout, so the two have to match:

```sh
mb worktree create --branch <branch>
mb git-sync import --worktree <worktree-id>
mb ci run --base origin/main --worktree <worktree-id>
mb worktree delete <worktree-id> --yes
```

Delete the worktree in a CI step that runs even when `mb ci run` fails, or each job leaves one on the instance. `mb worktree create` is refused while the sync type is `read-only`.

Needs `transformTests` (v65+, token transforms-testing).

On an instance that already holds the branch's content, `mb ci run --base origin/main` alone checks it. On a server without the lint report, `mb ci run` skips lint.

Use an API key in the Administrators group: only admins can read the lint report and create a worktree. The checkout needs `origin/main` and the full git history: with `actions/checkout`, set `fetch-depth: 0`.
