---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb api-key"
summary: "Manage API keys."
---

# mb api-key

Manage API keys.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

## mb api-key list

List API keys.

Only admins list API keys. Each shows its masked key; the key itself is never returned again after creation. `scope` is `workspace-manager` for a key the server refuses on every endpoint but the workspace manager\'s, and null for an ordinary key.

```sh
mb api-key list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb api-key list
mb api-key list --json
```

## mb api-key create

Create an API key acting as a member of a group.

The JSON body needs `name` and `group_id` (2 is Administrators). The key has the permissions of its group and of All Users, whichever grants more. No later read returns the key: without \--save-as-profile it\'s printed once, as `unmasked_key` under \--json, so store it where it\'s needed and never paste it into chat. Admins only.

With \--save-as-profile, the key is stored the way `mb auth login` stores one, in the OS keychain, and only its `masked_key` is printed, with `profile` and `url` in place of `unmasked_key` under \--json. A name that\'s already a profile is refused (exit 2) before any key is created. Without a keychain, a run whose stdin and stdout are both a terminal asks, before it creates the key, whether to write it in plaintext to the profiles file, and a no creates nothing; any other run is refused (exit 2) before any key is created, unless $MB_CLI_DISABLE_KEYRING=1 allows the plaintext file. If the key is created but can\'t be stored, it\'s printed once on stderr to save by hand, and the command exits 1. If the output fails after the key is stored (a `--fields` path the result lacks, a small `--max-bytes`), the error names the profile that holds the key, and the command exits 2.

Text output prints the key in the summary line, in the same form as `--json`.

```sh
mb api-key create [flags]
```

| Flag                        | Description                                                           |
| --------------------------- | --------------------------------------------------------------------- |
| `--save-as-profile <value>` | Store the key as a new profile with this name, for the same instance. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb api-key create --body '{"name":"ci","group_id":2}' --json
mb api-key create --body '{"name":"ci","group_id":5}' --save-as-profile ci
```

## mb api-key delete

Delete an API key by id.

Admins only. Any request that uses the key fails after that.

```sh
mb api-key delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | API key id.        |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb api-key delete 3 --yes
```
