---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "Find a command and fix a mistyped one"
summary: "How to look up a command or a flag, and how to read the error and the suggestion that the CLI prints for one it doesn't know."
---

# Find a command and fix a mistyped one

The help lists every command and every flag. When you type a command or a flag that the CLI doesn't know, it exits with code `2` and suggests the name you most likely meant. The CLI only suggests: it never runs a suggestion in place of what you typed.

## Look up a command in the help

`mb --help` lists the top-level commands. The help of a group lists the group's commands, and the help of a command lists its flags. Add `--json` to get the same help in a form that a program can read.

```sh
mb --help
mb card --help
mb card list --help
mb card list --help --json
```

Each command also has a section in the [command reference](../start.md).

## Read the error for an unknown command

An unknown command exits with code `2`, with or without `--help`. `mb card show 1` prints this error:

```text
unknown command: card show
Did you mean: mb card get?
Available: list, get, query, alerts, create, update, verify, archive
```

The first line names the path that failed. The second line suggests a command when one is closest, and the last line lists the group's commands. Here the command to run is [`mb card get`](../card.md#mb-card-get).

For an unknown top-level command, the last line points to the help instead. `mb dashbord list` prints this error:

```text
unknown command: dashbord
Did you mean: mb dashboard?
Run mb --help to see the commands
```

A command that an earlier release had names its successor in place of a suggestion: `mb transform-test` prints `unknown command: transform-test (use mb test, such as mb test list --type transform)`.

## Know which name the error suggests

The error suggests one name at most:

- When what you typed begins one name and no other, the error suggests that name. `mb transform can` suggests `mb transform cancel`.
- Otherwise, the error suggests the one nearest name. That name is at most two edits away, where a swap of two adjacent letters counts as one edit, and it's fewer edits away than the shorter of the two names has letters. `mb card lsit` suggests `mb card list`.
- When several names are equally near, the error suggests none.

A verb from another CLI suggests this CLI's verb for it, when the group has that verb:

| You type               | The error suggests                                 |
| ---------------------- | -------------------------------------------------- |
| `show`, `view`, `info` | `get`                                              |
| `ls`                   | `list`                                             |
| `cp`                   | `copy`                                             |
| `rm`, `remove`         | `delete`, or `archive` in a group without `delete` |

## Put a flag after the command

A flag goes after the command, not between a group and its command:

```sh
mb card list --profile dev
```

`mb card --profile dev list` fails with `--profile goes before or after the command, never inside it`. A flag that the CLI doesn't know, such as the one in `mb card --limt 5 list`, fails with `unknown flag: --limt` and no suggestion.

Under `--help`, the CLI doesn't report a word that may be a flag's value. It prints the help of the command reached so far, so `mb card --profile dev --help` prints the help of `mb card`.

## Fix an unknown flag

An unknown flag on a command also exits with code `2`. When it's a long flag (one that starts with `--`), the error suggests one flag that the command accepts, by the same rule as for a command. `mb card list --limt 5` prints this error:

```text
unknown flag: --limt
Did you mean: --limit?
```

The error never suggests `--version`. Only `mb --version` prints the version: a command accepts the flag and runs.

A flag named after one of the command's positional arguments gets the command's usage in place of a suggestion. `mb card get --id 1` prints `unknown flag: --id (this command takes <id>)`.

## Read the error in a script

Both errors go to stderr. As JSON, an error is an envelope with the same message, and a `code` to branch on: `usage.unknown-flag`, or `usage.unknown-command` for a command. The suggestion is in `message`, not in `remedies`:

```json
{
  "ok": false,
  "error": {
    "category": "config",
    "code": "usage.unknown-flag",
    "message": "unknown flag: --limt\nDid you mean: --limit?",
    "remedies": [],
    "exitCode": 2
  }
}
```

The two errors choose their format differently:

- The unknown-command error is JSON only when you pass `--json` or `--format json`. Otherwise it's plain text, also when stdout isn't a terminal. `--json` holds beside a `--format` that conflicts with it.
- The unknown-flag error follows the command's output format, which [Read and page through output](output.md) explains. It's JSON when you pass `--json` or `--format json`, and when stdout isn't a terminal and `--format` is `auto`, its default. Otherwise it's plain text, also when `--format` has a value that the CLI refuses or one that conflicts with `--json`.
