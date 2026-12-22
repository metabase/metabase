---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb auth"
summary: "Authenticate against a Metabase instance."
---

# mb auth

Authenticate against a Metabase instance.

Without a command, `mb auth` runs `mb auth login`.

Every command on this page takes the [output](start.md#output-flags) flags.

Agent skills:

- `mb skills get core`: authentication and named profiles

Each profile has its own credential. The default profile is `$MB_PROFILE`, or `default` when it\'s unset; `--profile <name>` (`-p`) picks another for any command. A probe reads the current user and the server\'s properties: `login` probes before it saves, `list` probes every profile again, and `status` reads only the cached probe.

## Where profiles are stored

Each profile\'s URL, auth method and last probe go in `profiles.json` (mode `0600`) in `$XDG_CONFIG_HOME/metabase-cli` (`~/.config/metabase-cli` by default), or `%APPDATA%\metabase-cli` on Windows. Secrets (an API key, or OAuth tokens) go in the OS keychain when there is one, and in the same file when there isn\'t.

## A probe checks the credential and caches the server

Other commands use the cached probe too, and probe again before a check that an old answer could get wrong. A successful probe replaces the cached one and clears `lastFailure`. A failed probe records `lastFailure` and leaves the cached probe, the URL and the credential as they were.

The text output of [`mb auth login`](#mb-auth-login) and [`mb auth status`](#mb-auth-status) shows the probed user, and all three commands show the role (`Admin` or `User`) and the Metabase version. The text output of `status` and [`mb auth list`](#mb-auth-list) also shows the skew, which `login` gives only as JSON. `--json` adds `edition`, `tokenFeatures`, `knownRange` (the Metabase majors this CLI knows) and the `features` map that an explained refusal names. The skew is one of:

| `skew` | Shown as |
| --- | --- |
| `supported` | supported |
| `older-than-known` | older than this CLI supports (vN min) |
| `newer-than-known` | newer than this CLI knows (vN max) |
| `development` | development build (newer than every release) |

## mb auth login

Log in to a Metabase instance for a profile.

Interactive login offers browser OAuth (recommended; Metabase v62.3.3+) or an API key — older servers fall back to the API key prompt automatically. Browser login opens Metabase, you sign in (password or SSO) and approve, and the CLI stores a refreshing access token. For CI/non-interactive use, supply an API key via \--api-key (`--api-key -` reads it from stdin), piped stdin, or $MB_API_KEY (first non-empty wins); any of these skips the browser flow, even on a TTY. The URL comes from \--url or $MB_URL, prompted when stdin is a TTY. The remote-sync worktree from \--worktree or $MB_WORKTREE_ID is stored on the profile, and every command connecting through it works there; a login naming none stores none. A login that isn\'t on a terminal fails without an API key. Unless \--skip-verify is given, login probes the server and saves no credential if the probe fails; an existing profile records the failure as `lastFailure`. The credential goes to the OS keychain, which on Linux without a Secret Service is the kernel\'s in-memory key store, cleared by a reboot or about three days without use. Without a keychain, a login whose stdin and stdout are both a terminal asks before writing the credential in plaintext to the profiles file, and any other login fails (exit 2) unless $MB_CLI_DISABLE_KEYRING=1 allows the plaintext file. A profile already stored in the plaintext file is re-saved there without a question.

Create an API key in **Admin** > **Settings** > **Authentication** > **API keys**. `--api-key -` keeps the key out of shell history.

```sh
mb auth login [flags]
```

| Flag                  | Description                                                                                            |
| --------------------- | ------------------------------------------------------------------------------------------------------ |
| `--url <value>`       | Metabase URL, including any subpath the instance is served under (`https://example.com/metabase`).     |
| `--api-key <value>`   | API key.                                                                                               |
| `--worktree <value>`  | Remote-sync worktree to work in: main, or a worktree id (default: the one you checked out, else main). |
| `--skip-preflight`    | Skip the client\'s version and license checks made before a request, and let the server answer.        |
| `--client-id <value>` | Pre-registered OAuth client id (when dynamic registration is disabled).                                |
| `--skip-verify`       | Save the credential without the probe that checks it.                                                  |

Also takes the [profile](start.md#profile-flags) flags.

Examples:

```sh
mb auth login
mb auth login --url https://metabase.example.com
echo $MB_API_KEY | mb auth login --url https://metabase.example.com
pass show metabase | mb auth login --url https://metabase.example.com --api-key -
mb auth login --profile staging --url https://staging.example.com
```

## mb auth status

Show authentication status for a profile.

Reads what the last probe cached, and never contacts the server. Shows the auth method (`OAuth` or `API key`), user, role, server version and skew.

```sh
mb auth status [flags]
```

Also takes the [profile](start.md#profile-flags) flags.

Examples:

```sh
mb auth status --json
mb auth status --profile staging
```

## mb auth list

List configured authentication profiles.

Probes every listed profile again, one at a time, which can refresh and save an expired OAuth token. `--limit` and `--offset` pick the profiles before any probe. `status` is `ok`, `auth-failed`, `network-error`, `server-error` or `not-probed` (no stored credential); for each `auth-failed` row, a warning gives the `mb auth login --profile <name>` command that renews it.

```sh
mb auth list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb auth list
mb auth list --json
```

## mb auth logout

Clear stored credentials for a profile.

Clears the local credentials first. For an OAuth profile it then revokes the tokens on the server, best-effort: a revocation failure only warns, so a slow or offline server never blocks the logout.

```sh
mb auth logout [flags]
```

| Flag    | Description                                          |
| ------- | ---------------------------------------------------- |
| `--yes` | Skip confirmation; without a TTY there\'s no prompt. |

Also takes the [profile](start.md#profile-flags) flags.

Examples:

```sh
mb auth logout --yes
mb auth logout --profile staging --yes
```
