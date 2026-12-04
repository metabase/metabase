# Metabase HTTP actions test backend

A fake 3rd-party backend for the HTTP actions e2e tests. It plays the services that actions call: a CRM, a
GitHub-shaped API, and an identity check. It also has one endpoint for each failure case Metabase has to handle.
Every request is logged, so a test can check exactly what Metabase sent.

## Run

Node 22.18 or later runs the TypeScript directly. There are no dependencies.

```sh
npm start          # node src/server.ts, on http://127.0.0.1:4600
npm test           # node --test
```

The e2e specs start it with the `startHttpActionsTestBackend` Cypress task, on port 4600 with the e2e JWT shared
secret, and stop it with `stopHttpActionsTestBackend`. Each test gets a fresh one, with an empty request log.

| Variable | Default | Purpose |
| --- | --- | --- |
| `PORT` | `4600` | port to listen on |
| `HOST` | `127.0.0.1` | use `0.0.0.0` when Metabase runs in Docker |
| `CRM_API_TOKEN` | `crm-test-token` | the Bearer token the CRM endpoints accept |
| `GITHUB_TOKEN` | `github-test-token` | the Bearer token the GitHub mock accepts |
| `JWT_SHARED_SECRET` | `test-jwt-shared-secret` | must equal Metabase's `jwt-shared-secret`; verifies `X-Metabase-Identity` |
| `JWT_ATTRIBUTE_EMAIL`, `_FIRSTNAME`, `_LASTNAME`, `_GROUPS` | `email`, `first_name`, `last_name`, `groups` | the claim names, matching Metabase's `jwt-attribute-*` settings |
| `EXPECTED_AUDIENCE` | the request's hostname | the `aud` the identity token must carry |

## Endpoints

| Endpoint | What it's for |
| --- | --- |
| `POST /api/v2/deals/:dealId/discounts` | The discount request from the design's first example. Needs `Authorization: Bearer $CRM_API_TOKEN`. JSON body `{discount, reason?, priority?, requested_by?}`. `discount` must be a number: a string means a placeholder lost its type. Over 50 is 422 `{error: {message}}`. Over 15 is `pending_approval`, unless a valid identity is in the `Finance` group. `X-Idempotency-Key` replays the first response, with `Idempotent-Replayed: true`. 201 `{id, status, approved_by, source, ...}`. |
| `GET /api/v2/deals/:dealId?fields=name,amount` | a GET with a query and no body. Deals 1 to 999 exist; others are 404. |
| `DELETE /api/v2/deals/:dealId/discounts` | a DELETE with a JSON body `{ids: [...]}` |
| `POST /api/v2/notes` | needs a form body (`application/x-www-form-urlencoded`), otherwise 415 |
| `POST /api/v2/notes/text` | needs a `text/plain` body, otherwise 415 |
| `ANY /identity/whoami` | Verifies `X-Metabase-Identity`: HS256 with `JWT_SHARED_SECRET`, `metabase/token_use: http-action-identity`, `exp`, `iat`, `aud`, and `htm` / `htu` against this request. Returns `{user, claims}`, or 401 with the reason. The CRM endpoints check the same header when it's present. |
| `POST /github/repos/:owner/:repo/issues` | GitHub's create-issue. Needs `Bearer $GITHUB_TOKEN`, `Accept: application/vnd.github+json` and `X-GitHub-Api-Version: 2022-11-28`. 201 `{number, html_url, ...}`, or GitHub's 422 `Validation Failed` without a title. |
| `ANY /scenarios/status/:code` | any status from 200 to 599, with `{error: {message}}` (no body for 204 and 304) |
| `ANY /scenarios/slow?ms=1000` | answers after a delay, up to 120000 ms: timeouts |
| `ANY /scenarios/large?bytes=2097152` | a JSON body of that size, up to 50 MB: the 1 MB response cap |
| `ANY /scenarios/text-error` | 400 `text/plain`: the plain-text message fallback |
| `ANY /scenarios/not-json` | 200 HTML: an invalid response when `result` paths are declared |
| `ANY /scenarios/redirect?to=` | a 302, which Metabase must not follow |
| `ANY /scenarios/echo-secret` | a 400 whose message repeats the `Authorization` header: secret masking |
| `ANY /scenarios/nested-error` | 422 with `errors[0].text` and `error['detail.text']`: error paths |
| `ANY /scenarios/success-shapes` | 200 with `data.items[1].name` and `dotted.key`: result paths |
| `ANY /echo/*` | Returns `{method, path, rawPath, query, rawQuery, headers, contentType, contentLength, bodyKind, body, rawBody, identity}`. Use it to check URL encoding, kept value types, body encodings, the default `Content-Type`, `Content-Length: 0` and masking. |
| `GET /__requests?limit=N`, `DELETE /__requests` | the request log, newest last, and clearing it |
| `GET /__health` | `{ok: true}` |

## Metabase setup

- Metabase needs `MB_HTTP_REQUEST_ALLOWED_NETWORKS=allow-all`, since the default blocks localhost. The e2e runner
  sets it (`e2e/runner/cypress-runner-backend.js`).
- Secret `crm_api_token` = `crm-test-token`, with allowed origin `http://127.0.0.1:4600`. The origin must say
  `http://`, since https is the default.
- Env value `crm_base_url` = `http://127.0.0.1:4600`.
- For `sign_identity`: JWT SSO configured with the same shared secret as `JWT_SHARED_SECRET`, and
  `http://127.0.0.1:4600` in `http-request-identity-allowed-origins`.

The backend listens on `127.0.0.1` only, so use that address rather than `localhost`, which can resolve to `::1`.

`actions/` holds the HTTP action YAML matching these endpoints:

| File | Exercises |
| --- | --- |
| `request_discount.yaml` | the design's first example, with `discount_pct` up to 100 so that the CRM itself refuses over 50 |
| `whoami.yaml` | the signed identity |
| `echo_types.yaml` | parameter types, URL encoding, optional `[[...]]` blocks |
| `nested_error.yaml` | `error_message` paths |
