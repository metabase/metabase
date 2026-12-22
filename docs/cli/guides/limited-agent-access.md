---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "Give an agent limited access"
summary: "Give an agent an API key that reaches only what it needs, and keep All Users from granting it more."
---

# Give an agent limited access

Metabase checks every request made with an API key against the permissions of the key's group and of All Users, whichever grants more, and a new group starts with the data permissions All Users has. To limit an agent, restrict All Users first, then give the agent a key in a group of its own. Steps 2, 4 and 8 need an admin profile, `admin` below.

1. Restricting All Users changes what every person and every other API key can do, and setting its **Subscriptions and Alerts** to "No" stops people from creating alerts and subscriptions, unless another of their groups has it set to "Yes". So first give people the access they need through other groups. Then, in **Admin** > **Permissions**, restrict All Users to no more than the agent may have. Where the **Application** tab exists, set **Subscriptions and Alerts** to "No" for All Users. Without that tab, the agent can create alerts that send the results it can read to any email address.
2. Create a group for the agent with [`mb group create`](../group.md#mb-group-create) and note its `id`. It starts with the data permissions step 1 left All Users.
3. In **Admin** > **Permissions**, grant the group only what the agent needs, such as one collection and **Create queries** "Query builder only" on one database ("Query builder and native" for SQL).
4. Create a key in the group with [`mb api-key create`](../api-key.md#mb-api-key-create), never in Administrators (`group_id` 2), and pipe it into a profile named `agent` with [`mb auth login`](../auth.md#mb-auth-login), so the key is never printed. Run the login as the agent's own OS user, as in `… | sudo -H -u <agent-user> env MB_CLI_DISABLE_KEYRING=1 mb auth login …`, or in its container, so the agent has no other profile and no `MB_API_KEY`. The server limits the key, not the machine. On Linux without a Secret Service, such as a headless server, log in with `MB_CLI_DISABLE_KEYRING=1`, which writes the key to the agent user's `profiles.json`: otherwise the key goes to the kernel's key store, which is in memory, and a reboot loses it with no warning. If the agent runs as your own OS user, create and store the key in one command with `--save-as-profile agent` instead, and start the agent where `MB_API_KEY` is unset, since it overrides the profile. That agent can still use your other profiles, such as `admin`: the metabase-cli skill tells it to stay on `MB_PROFILE`, but nothing on the machine stops it.
5. Check the key with [`mb query`](../query.md): a query on the database the agent may use prints rows, and one on any other database is refused.
6. Run the agent with `MB_PROFILE=agent`.
7. Admin-only commands, such as `mb lint`, `mb setting list`, `mb api-key` and `mb group`, exit 1 with the server's 403 message, for example `You don't have permissions to do that.` The lint stage of `mb ci run` stops with `ci.lint-forbidden`.
8. To revoke access, or after a failed login, find the key's `id` with [`mb api-key list`](../api-key.md#mb-api-key-list) and delete it with [`mb api-key delete`](../api-key.md#mb-api-key-delete).

```sh
# Restrict All Users in Admin > Permissions (step 1) first.
mb group create --profile admin --body '{"name":"Agents"}' --json
# Grant the group its permissions (step 3) before you create the key.
mb api-key create --profile admin --body '{"name":"agent","group_id":<id>}' --json \
  | jq -r .unmasked_key \
  | MB_CLI_DISABLE_KEYRING=1 mb auth login --profile agent --api-key - --url https://m.example.com   # this end as the agent's OS user
# Or, for an agent run as your own OS user, in place of the pipe above:
mb api-key create --profile admin --body '{"name":"agent","group_id":<id>}' --save-as-profile agent
mb query --profile agent --file allowed.json      # prints rows
mb query --profile agent --file not-allowed.json  # You do not have permissions to run this query.
MB_PROFILE=agent <agent-command>
mb api-key list --profile admin
mb api-key delete <key-id> --yes --profile admin
```

Needs `mcpServer` (v60+).

MCP clients can use Metabase's MCP server at `/api/metabase-mcp` instead. Approve the connection as a limited user, never an admin.

Needs `mcpServerOAuthOnly` (v65+).

The MCP server takes only OAuth tokens, so the agent sees what the approving user sees, and scopes only choose its tools.
