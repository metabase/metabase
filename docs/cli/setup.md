---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb setup"
summary: "Complete the initial setup wizard with a default user."
---

# mb setup

Complete the initial setup wizard with a default user.

Runs once, on an instance that isn\'t set up yet, and fails on any other, so it\'s mostly for bootstrapping local and test instances.

Like every command that reaches a server, `setup` needs a URL and a credential (`--url` and `--api-key`, `$MB_URL` and `$MB_API_KEY`, or a profile), and exits 2 without one, though an instance that isn\'t set up has no API key yet.

It prints `Metabase setup complete.` in text. In JSON, or with `--full`, it prints the admin\'s `email` and the `site_name` it set up instead, read from the body, and `--fields` prints only the ones it names, in either format. The server answers with a session for the new admin, which is a credential, so no format prints it, `--full` included.

The body carries the setup token, the default user, and a `prefs` block with `site_name`. The token is the `setup-token` that the server\'s public session properties carry before setup.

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
