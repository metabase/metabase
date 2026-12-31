# HTTP actions 14 of 25: HTTP action page: Definition and Dependencies tabs

### Stack

1. #90696 HTTP actions 1 of 25: tenant groups view data actions, so data apps run them for tenant users
2. #90697 HTTP actions 2 of 25: http-request module: send under the network policy, mask secrets, map responses; serialization child options
3. #90698 HTTP actions 3 of 25: render request templates, sign the user's identity, prepare a call
4. #90699 HTTP actions 4 of 25: secrets, variables and services: tables, models, serialization, remote sync
5. #90700 HTTP actions 5 of 25: the http_action type, checked on every write; superuser-only reads, read-only folders
6. #90701 HTTP actions 6 of 25: /api/ee/http-service; HTTP actions with their services in import/export, usages and the dependency graph
7. #90702 HTTP actions 7 of 25: run HTTP actions under a grant; refusals; the admin test endpoint
8. #90703 HTTP actions 8 of 25: data apps run the HTTP actions they list: grant, throttle, runnable header, app identity, Monitor log
9. #90704 HTTP actions 9 of 25: dev preview runs HTTP action files; the SDK bundle executes HTTP action declarations
10. #90705 HTTP actions 10 of 25: defineHttpAction: generated declarations, typed useAction, canExecute
11. #90706 HTTP actions 11 of 25: built-in HTTP services
12. #90707 HTTP actions 12 of 25: statuses of HTTP actions and services
13. #90708 HTTP actions 13 of 25: Data Studio lists HTTP actions under Data actions, and services under Services
14. **#90709 HTTP actions 14 of 25: HTTP action page: Definition and Dependencies tabs (this PR)**
15. #90710 HTTP actions 15 of 25: HTTP action page: Parameters, Response and Test tabs
16. #90711 HTTP actions 16 of 25: the dependency graph shows services, secrets and variables; a service's page and its lists
17. #90712 HTTP actions 17 of 25: secret and variable pages of a service
18. #90713 HTTP actions 18 of 25: a data app's Actions tab lists its shared actions; e2e for HTTP actions
19. #90714 HTTP actions 19 of 25: failure conditions, GraphQL bodies and template escapes
20. #90715 HTTP actions 20 of 25: result cache: declared, refused on writes, served per node within upstream limits
21. #90716 HTTP actions 21 of 25: clear an HTTP action's result cache; caches in Data Studio
22. #90717 HTTP actions 22 of 25: SDK: cached reads through RTK Query, and the testing library's fake of them
23. #90718 HTTP actions 23 of 25: SDK: useActionQuery, with its testing-API cases
24. #90719 HTTP actions 24 of 25: SDK: useActionInfiniteQuery, with maxPages and enabled, and its testing-API cases
25. #90720 HTTP actions 25 of 25: list parameters and the built-in Linear service, with e2e

### Description

An HTTP action opens its page at its Data actions URL, read-only under a "Managed in git" banner, and with a banner when it's archived. Its Definition tab shows its description and its request after what its service gives: the service's URL before the path, the service's headers above its own, and the secrets and variables it uses, as the server lists them, with whether they're set or use the service's default. Its sections use the data test section, moved to Data Studio's common components. With the dependencies feature, its Dependencies tab shows it in the dependency graph.

Split from #89058, closed when the stack went from 9 PRs to 25; its review threads stay there.

### How to verify

- Frontend: `node_modules/.bin/jest enterprise/frontend/src/metabase-enterprise/http-actions/pages/HttpActionPage/HttpActionPage.unit.spec.tsx`
- `bun run type-check-pure` and `bun run lint-eslint-pure` stay clean.

Part of https://linear.app/metabase/issue/DAT-162

