# Let users see and revoke their own OAuth grants

### Description

Users could not see or revoke their approval of an MCP client or the Metabase CLI. Account settings gets a Connected apps tab backed by `GET` and `DELETE /api/oauth/grants`, login session only. The admin log shows Revoked events. No migration.

A revoke records a `revoked` client event, and token lookups refuse every token of a revoked grant, so tokens a refresh in flight mints are dead too. Re-approving revokes the old tokens. `/oauth/token` is unchanged.

Also:
- The consent page labels redirects like the new tab.
- `useConfirmation` returns focus to its opener.
- `useRevocation` moved to common hooks; failure toasts show the server's message.
- `request/login-session?` replaces three copies of a session check.
- `revokeOAuthGrant` joins the contract baseline (string path id).

### How to verify

1. Approve an MCP client or the CLI. Account settings > Connected apps shows it.
2. Revoke it. The card disappears.
3. Its bearer token gets 401 on `GET /api/user/current`; its refresh token gets `invalid_grant`.
4. Approve it again. New tokens work, old ones stay refused.
5. Admin > AI > MCP > Authorizations shows a Revoked row.

### Demo

`r16-list-light.png`, `r16-revoke-toast-light.png`, `2026-12-17T01-00-37_r14-claim2-admin-authorizations-log.png`

### Checklist

- [x] Tests have been added/updated to cover changes in this PR
- [ ] If adding new Loki tests: they pass [stress testing](https://github.com/metabase/metabase/actions/workflows/loki-stress-test-flake-fix.yml)

