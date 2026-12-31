# Admins can open a client's detail sidebar

Adds the `GET /api/ee/oauth-client-management/:client-id` endpoint - list a single OCM plus the client's users, with counts for its tokens.

In the UI, clicking a row on the OAuth clients page opens a detail sidebar, showing its details, users, and 20 most recent Authorization log events.

<!-- stack-table:start -->
### OAuth client management: all the PRs

**Groundwork.** Independent PRs against `master` (all merged).

| PR |
|---|
| ~~[Generic per-key throttle cache](https://github.com/metabase/metabase/pull/89941)~~ |
| ~~[OAuth backend test helpers](https://github.com/metabase/metabase/pull/89942)~~ |
| ~~[Shared Cypress OAuth helpers](https://github.com/metabase/metabase/pull/89943)~~ |
| ~~[Shared detail sidebar pieces](https://github.com/metabase/metabase/pull/89944)~~ |
| ~~[Shared monitor table and date display](https://github.com/metabase/metabase/pull/89945)~~ |
| ~~[Shared monitor filter and URL helpers](https://github.com/metabase/metabase/pull/89946)~~ |
| ~~[Shared revocation hook](https://github.com/metabase/metabase/pull/89947)~~ |

**The feature.** A stack on top of the groundwork: each PR builds on the one above it. Review in order.

| | PR |
|--:|---|
| 1 | [Monitor gains an "OAuth clients" item with an upsell page](https://github.com/metabase/metabase/pull/90249) |
| 2 | [Record when each OAuth client was last used](https://github.com/metabase/metabase/pull/90250) |
| 3 | [A revoked OAuth client cannot be used](https://github.com/metabase/metabase/pull/90251) |
| 4 | [Admins can list OAuth clients](https://github.com/metabase/metabase/pull/90252) |
| 5 | [Admins can filter the OAuth client list](https://github.com/metabase/metabase/pull/90253) |
| 6 | Admins can open a client's detail sidebar 👈 this PR |
| 7 | [Admins can revoke OAuth clients](https://github.com/metabase/metabase/pull/90960) |
| 8 | [End-to-end scenario for OAuth client management](https://github.com/metabase/metabase/pull/90961) |

<!-- stack-table:end -->

