---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "Metabase CLI command reference"
summary: "Each mb command, with its arguments, flags, examples, and the Metabase features it needs."
---

# Metabase CLI command reference

`mb` is the command-line client for Metabase. To install it and log in, see [Metabase CLI](../installation-and-operation/metabase-cli.md).

These pages describe version 0.10.3 of the CLI.

Agent skills:

- `mb skills get core`: auth, and the conventions every command shares
- `mb skills get data-workflow`: guided end-to-end: raw data → clean tables → metrics → answers → dashboards

## Guides

| Guide                                                            | Description                                                                                                                                                                                                                      |
| ---------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| [Get common tasks done](guides/common-tasks.md)                  | Short command sequences that log in from CI or to several instances, set up an AI agent to build content, save query results to a file, run a transform and its tests, sync content with git, and check a branch before merging. |
| [Find a command and fix a mistyped one](guides/find-commands.md) | How to look up a command or a flag, and how to read the error and the suggestion that the CLI prints for one it doesn\'t know.                                                                                                   |
| [Handle errors in a script](guides/handle-errors.md)             | What a command\'s exit code means, how a failure prints as JSON, and which error codes to branch on.                                                                                                                             |
| [Give an agent limited access](guides/limited-agent-access.md)   | Give an agent an API key that reaches only what it needs, and keep All Users from granting it more.                                                                                                                              |
| [Read and page through output](guides/output.md)                 | How list and get commands print what they find, how to narrow it, cap it, and read the rest, and what a command shows while it waits.                                                                                            |

## Commands

| Command                                          | Description                                              |
| ------------------------------------------------ | -------------------------------------------------------- |
| [mb auth](auth.md)                               | Authenticate against a Metabase instance.                |
| [mb db](db.md)                                   | Inspect and sync databases; turn data actions on or off. |
| [mb table](table.md)                             | Manage tables.                                           |
| [mb field](field.md)                             | Manage fields.                                           |
| [mb upload](upload.md)                           | Upload CSV files into Metabase.                          |
| [mb content-translation](content-translation.md) | Download or replace the content translation dictionary.  |
| [mb card](card.md)                               | Manage cards (questions, models, metrics).               |
| [mb dashboard](dashboard.md)                     | Manage dashboards.                                       |
| [mb subscription](subscription.md)               | Manage subscriptions (scheduled dashboard delivery).     |
| [mb data-action](data-action.md)                 | Manage data actions.                                     |
| [mb data-app](data-app.md)                       | Manage data apps.                                        |
| [mb api-key](api-key.md)                         | Manage API keys.                                         |
| [mb alert](alert.md)                             | Manage alerts (scheduled card delivery on a condition).  |
| [mb collection](collection.md)                   | Manage collections.                                      |
| [mb library](library.md)                         | Curate the Library — publish trusted tables.             |
| [mb document](document.md)                       | Manage documents.                                        |
| [mb glossary](glossary.md)                       | Manage the glossary of business terms.                   |
| [mb group](group.md)                             | Manage permission groups (user groups).                  |
| [mb transform](transform.md)                     | Manage transforms.                                       |
| [mb transform-index](transform-index.md)         | Inspect the indexes on a transform\'s output table.      |
| [mb transform-job](transform-job.md)             | Manage transform jobs.                                   |
| [mb transform-tag](transform-tag.md)             | Manage transform tags.                                   |
| [mb test](test.md)                               | Manage data tests that check an entity\'s query.         |
| [mb test-fixture](test-fixture.md)               | Manage test fixtures — saved input rows for data tests.  |
| [mb test-suite](test-suite.md)                   | Manage test suites — sets of data tests run together.    |
| [mb ci](ci.md)                                   | Check a branch, or the whole instance, the way CI does.  |
| [mb lint](lint.md)                               | Check the instance\'s content against the lint rules.    |
| [mb setting](setting.md)                         | Inspect and update settings.                             |
| [mb search](search.md)                           | Search content (cards, dashboards, collections, …).      |
| [mb open](open.md)                               | Open Metabase content in the browser, or print its URL.  |
| [mb serialization](serialization.md)             | Check, tidy and convert serialized content.              |
| [mb git-sync](git-sync.md)                       | Sync Metabase content with a git remote.                 |
| [mb workspace](workspace.md)                     | Manage workspaces.                                       |
| [mb worktree](worktree.md)                       | Manage remote-sync worktrees, each on its own branch.    |
| [mb setup](setup.md)                             | Complete the initial setup wizard with a default user.   |
| [mb snippet](snippet.md)                         | Manage native query snippets.                            |
| [mb segment](segment.md)                         | Manage segments.                                         |
| [mb measure](measure.md)                         | Manage measures.                                         |
| [mb dependency](dependency.md)                   | Trace what content depends on and what depends on it.    |
| [mb timeline](timeline.md)                       | Manage timelines (events annotating time-series charts). |
| [mb timeline-event](timeline-event.md)           | Manage timeline events; list with `mb timeline events`.  |
| [mb eid](eid.md)                                 | Translate entity ids (string EIDs) to numeric ids.       |
| [mb query](query.md)                             | Run, compile, or inspect an ad-hoc MBQL or native query. |
| [mb schema](schema.md)                           | Print the schema of a command\'s JSON body or output.    |
| [mb uuid](uuid.md)                               | Mint random UUID v4 strings.                             |
| [mb nano-id](nano-id.md)                         | Mint random NanoIDs, the entity IDs of Metabase content. |
| [mb upgrade](upgrade.md)                         | Upgrade the CLI itself to the latest published release.  |
| [mb doctor](doctor.md)                           | Check the CLI\'s setup and its connection to Metabase.   |
| [mb skills](skills.md)                           | Read bundled skills; consult the matching one first.     |
| [mb complete](complete.md)                       | Print the Tab completion script for a shell.             |

Some commands and flags need a newer Metabase or a paid plan. Their text names the feature they need, with the servers that have it: `v59+` is Metabase 59 and later, and `token dependencies` is a license that includes the `dependencies` token feature.

`mb schema <command>` prints the JSON Schema of the body a command reads, and `mb schema <command> --output` the schema of what it prints.

## Shared flags

Many commands take one or more of these flag sets. Each page names the sets its commands take.

### Output flags

| Flag                  | Description                                                      |
| --------------------- | ---------------------------------------------------------------- |
| `--format <value>`    | auto \| json \| text. Default: `auto`.                           |
| `--json`              | Shorthand for `--format json`.                                   |
| `--full`              | Return the full object instead of the compact one.               |
| `--fields <value>`    | Comma-separated dot-paths to keep; can\'t be used with `--full`. |
| `--max-bytes <value>` | Output size cap; 0 disables. Default: `24576`.                   |

`--format auto` prints text on a terminal and JSON otherwise.

### Format flags

| Flag               | Description                            |
| ------------------ | -------------------------------------- |
| `--format <value>` | auto \| json \| text. Default: `auto`. |
| `--json`           | Shorthand for `--format json`.         |

`--format auto` prints text on a terminal and JSON otherwise.

### List flags

| Flag               | Description                                                                                 |
| ------------------ | ------------------------------------------------------------------------------------------- |
| `--limit <value>`  | Max items to return (default: as many as fit the output cap).                               |
| `--offset <value>` | Start at this item index; pass the previous run\'s `next_offset` to continue. Default: `0`. |

### Body flags

| Flag             | Description             |
| ---------------- | ----------------------- |
| `--body <value>` | Inline JSON body.       |
| `--file <value>` | Path to JSON body file. |

To read the body from stdin, pass `--file -`. With neither flag, piped stdin is the body if it starts within 500 ms, so pass `--file -` for a slower pipe. Under `--api-key -`, stdin holds the key, so pass the body with `--body` or a `--file` path.

### Profile flags

| Flag                    | Description                                             |
| ----------------------- | ------------------------------------------------------- |
| `-p, --profile <value>` | Named profile (default: $MB_PROFILE, else \'default\'). |

### Connection flags

| Flag                 | Description                                                                                            |
| -------------------- | ------------------------------------------------------------------------------------------------------ |
| `--url <value>`      | Metabase URL.                                                                                          |
| `--api-key <value>`  | API key, or `-` to read it from stdin.                                                                 |
| `--worktree <value>` | Remote-sync worktree to work in: main, or a worktree id (default: the one you checked out, else main). |
| `--skip-preflight`   | Skip the client\'s version and license checks made before a request, and let the server answer.        |

`--url` includes any subpath the instance is served under (`https://example.com/metabase`).

A flag you leave out takes its value from the environment, then from the profile: `--url` from `$MB_URL`, `--api-key` from `$MB_API_KEY` and `--worktree` from `$MB_WORKTREE_ID`. The profile\'s worktree applies only while the CLI connects to the profile\'s own URL. With no worktree from either place, the CLI works in the one you checked out, else in `main`. A worktree id needs `remoteSyncWorktrees` (v66+, token remote_sync); `main` works on every server.

A key passed as `--api-key <value>` shows in `ps` and in shell history; `$MB_API_KEY` or `--api-key -` with the key piped in keeps it out of `ps`, and out of shell history too when the key comes from a file, a secret manager or a variable set outside the shell rather than being typed.

Every `MB_` variable also has a deprecated `METABASE_` name, which the CLI reads, with a warning, when the `MB_` one is unset.

The CLI is built against Metabase 58 through 66. On a release outside that range, commands still run, with a notice on stderr.

The CLI refuses a request before it sends it only when a server without the feature would give a wrong answer instead of an error. `--skip-preflight` sends the request anyway, with a warning on stderr.

`MB_CLI_SKIP_PREFLIGHT=1` does the same as `--skip-preflight` on every command, and `--no-skip-preflight` overrides it for one.
