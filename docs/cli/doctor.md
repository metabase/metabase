---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb doctor"
summary: "Check the CLI's setup and its connection to Metabase."
---

# mb doctor

Check the CLI\'s setup and its connection to Metabase.

Runs these checks in this order and reports each as `ok`, `warn`, `fail` or `skipped`: `node` (the Node version satisfies the CLI\'s `engines`), `cli-version` (the CLI is the latest release on npm; skipped when the registry can\'t be reached), `config` (a profile, a URL and a credential are found, and where each came from), `credential-storage` (the credential is in the OS keychain, or in the plaintext profiles file, which warns), `keychain` (the OS keychain writes, reads and deletes a test entry no profile uses; it fails only when the credential in use is in the keychain, and warns otherwise), `server` (the server answers), `credential` (the server accepts the credential: its user, and whether they\'re an admin), `server-version` (the server is in the range this CLI supports), `premium-features` (what the server\'s license grants, for information), and `worktree` (a configured worktree exists on the server). A check that needs an earlier one is skipped when that one didn\'t pass.

Under `MB_CLI_DISABLE_KEYRING=1`, `credential-storage` warns and `keychain` is skipped. Text prints a line per check, then the fix for each warning and failure; JSON is the list of `{check, status, detail, fix}`. No output holds a secret. Exits 1 when a check failed, else 0: warnings don\'t fail. It changes nothing, except to save a refreshed OAuth token, as any command does.

It runs on every supported server, and needs `remoteSyncWorktrees` (v66+, token remote_sync) only to look up a worktree id that `--worktree`, `MB_WORKTREE_ID` or the profile sets. It asks the server for the worktree that\'s set, `main` included, so a server that lets only an admin choose a worktree fails the `worktree` check for anyone else.

```sh
mb doctor [flags]
```

| Flag                 | Description                                             |
| -------------------- | ------------------------------------------------------- |
| `--registry <value>` | npm registry URL (default: https://registry.npmjs.org). |

Takes the [format](start.md#format-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Needs `remoteSyncWorktrees` (v66+, token remote_sync).

Examples:

```sh
mb doctor
mb doctor --json
mb doctor --profile staging
```
