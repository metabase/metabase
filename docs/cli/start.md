---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "Metabase CLI command reference"
summary: "Each mb command, with its arguments, flags, examples, and the Metabase features it needs."
---

# Metabase CLI command reference

`mb` is the command-line client for Metabase. To install it and log in, see [Metabase CLI](../installation-and-operation/metabase-cli.md).

These pages describe version 0.6.1 of the CLI.

Agent skills:

- `mb skills get core`: auth, conventions, and per-resource footguns
- `mb skills get data-workflow`: guided end-to-end: raw data → clean tables → metrics → answers → dashboards

## Guides

| Guide                                            | Description                                                                                      |
| ------------------------------------------------ | ------------------------------------------------------------------------------------------------ |
| [Read and page through output](guides/output.md) | How list and get commands print what they find, and how to narrow it, cap it, and read the rest. |

## Commands

| Command                                          | Description                                                                                                                           |
| ------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------- |
| [mb auth](auth.md)                               | Authenticate against a Metabase instance.                                                                                             |
| [mb db](db.md)                                   | Inspect and sync Metabase databases, and turn their data actions on or off.                                                           |
| [mb table](table.md)                             | Manage Metabase tables.                                                                                                               |
| [mb field](field.md)                             | Manage Metabase fields.                                                                                                               |
| [mb upload](upload.md)                           | Upload CSV files into Metabase.                                                                                                       |
| [mb content-translation](content-translation.md) | Download or replace the content translation dictionary.                                                                               |
| [mb card](card.md)                               | Manage Metabase cards (questions, models, metrics).                                                                                   |
| [mb dashboard](dashboard.md)                     | Manage Metabase dashboards.                                                                                                           |
| [mb subscription](subscription.md)               | Manage Metabase dashboard subscriptions (scheduled dashboard delivery).                                                               |
| [mb data-action](data-action.md)                 | Manage Metabase data actions.                                                                                                         |
| [mb data-app](data-app.md)                       | Manage Metabase data apps.                                                                                                            |
| [mb api-key](api-key.md)                         | Manage Metabase API keys.                                                                                                             |
| [mb alert](alert.md)                             | Manage Metabase question alerts (scheduled card delivery on a send condition).                                                        |
| [mb collection](collection.md)                   | Manage Metabase collections.                                                                                                          |
| [mb library](library.md)                         | Curate the Metabase Library — publish trusted tables to its Data collection.                                                          |
| [mb document](document.md)                       | Manage Metabase documents.                                                                                                            |
| [mb glossary](glossary.md)                       | Manage the Metabase glossary of business terms.                                                                                       |
| [mb group](group.md)                             | Manage permission groups (user groups).                                                                                               |
| [mb transform](transform.md)                     | Manage Metabase transforms.                                                                                                           |
| [mb transform-index](transform-index.md)         | Inspect the indexes on a transform\'s output table.                                                                                   |
| [mb transform-job](transform-job.md)             | Manage Metabase transform jobs.                                                                                                       |
| [mb transform-tag](transform-tag.md)             | Manage Metabase transform tags.                                                                                                       |
| [mb test](test.md)                               | Manage data tests — fixtures and expectations that check an entity\'s query.                                                          |
| [mb test-suite](test-suite.md)                   | Manage test suites — named sets of data tests run together.                                                                           |
| [mb ci](ci.md)                                   | Check a branch\'s content the way CI does.                                                                                            |
| [mb lint](lint.md)                               | Check the instance\'s content against the lint rules.                                                                                 |
| [mb setting](setting.md)                         | Inspect and update Metabase settings.                                                                                                 |
| [mb search](search.md)                           | Search Metabase content (cards, dashboards, collections, …).                                                                          |
| [mb git-sync](git-sync.md)                       | Sync Metabase content with a git remote.                                                                                              |
| [mb workspace](workspace.md)                     | Manage workspaces.                                                                                                                    |
| [mb worktree](worktree.md)                       | Manage remote-sync worktrees, copies of the synced content each on its own branch.                                                    |
| [mb setup](setup.md)                             | Complete the initial Metabase setup wizard with a default user.                                                                       |
| [mb snippet](snippet.md)                         | Manage Metabase native query snippets.                                                                                                |
| [mb segment](segment.md)                         | Manage Metabase segments.                                                                                                             |
| [mb measure](measure.md)                         | Manage Metabase measures.                                                                                                             |
| [mb dependency](dependency.md)                   | Trace what Metabase content depends on and what depends on it.                                                                        |
| [mb timeline](timeline.md)                       | Manage Metabase timelines (event annotations for time-series charts).                                                                 |
| [mb timeline-event](timeline-event.md)           | Manage events on Metabase timelines (list them with `mb timeline events`).                                                            |
| [mb eid](eid.md)                                 | Translate Metabase entity ids (string EIDs) to numeric ids.                                                                           |
| [mb query](query.md)                             | Run, compile, or inspect an ad-hoc MBQL or native query.                                                                              |
| [mb schema](schema.md)                           | Print the schema of a command\'s JSON body or output.                                                                                 |
| [mb uuid](uuid.md)                               | Mint random UUID v4 strings.                                                                                                          |
| [mb nano-id](nano-id.md)                         | Mint random NanoIDs, the entity IDs Metabase serializes content by.                                                                   |
| [mb upgrade](upgrade.md)                         | Upgrade the Metabase CLI itself to the latest published release.                                                                      |
| [mb skills](skills.md)                           | Read CLI-bundled skills — always consult the matching skill before acting on a task; they are the source of truth for every workflow. |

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

To read the body from stdin, pass `--file -`. With neither flag, piped stdin is the body if it starts within 500 ms, so pass `--file -` for a slower pipe.

### Profile flags

| Flag                    | Description                                             |
| ----------------------- | ------------------------------------------------------- |
| `-p, --profile <value>` | Named profile (default: $MB_PROFILE, else \'default\'). |

### Connection flags

| Flag                 | Description                                                                                            |
| -------------------- | ------------------------------------------------------------------------------------------------------ |
| `--url <value>`      | Metabase URL.                                                                                          |
| `--api-key <value>`  | API key.                                                                                               |
| `--worktree <value>` | Remote-sync worktree to work in: main, or a worktree id (default: the one you checked out, else main). |
| `--skip-preflight`   | Skip the client\'s version and license checks made before a request, and let the server answer.        |

`--url` includes any subpath the instance is served under (`https://example.com/metabase`).

A flag you leave out takes its value from the environment, then from the profile: `--url` from `$MB_URL`, `--api-key` from `$MB_API_KEY` and `--worktree` from `$MB_WORKTREE_ID`. The profile\'s worktree applies only while the CLI connects to the profile\'s own URL. With no worktree from either place, the CLI works in the one you checked out, else in `main`.

`MB_CLI_SKIP_PREFLIGHT=1` does the same as `--skip-preflight`.
