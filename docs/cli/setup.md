---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb setup"
summary: "Complete the initial Metabase setup wizard with a default user."
---

# mb setup

Complete the initial Metabase setup wizard with a default user.

Like every command that reaches a server, `setup` needs a URL and a credential (`--url` and `--api-key`, `$MB_URL` and `$MB_API_KEY`, or a profile), and exits 2 without one, though an instance that isn\'t set up has no API key yet.

Bootstraps a Metabase instance that isn\'t set up yet. The body carries the setup token, the default user, and a `prefs` block with `site_name`. The token is the `setup-token` that the server\'s public session properties carry before setup.

```sh
mb setup [flags]
```

Takes the [output](start.md#output-flags), [body](start.md#body-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Examples:

```sh
cat setup.json | mb setup
mb setup --file setup.json
mb setup --body '{"token":"<setup-token>","user":{"email":"a@b.c","password":"..."},"prefs":{"site_name":"Acme"}}'
```
