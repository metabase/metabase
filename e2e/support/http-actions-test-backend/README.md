# Metabase HTTP actions test backend

A fake 3rd-party backend for the HTTP actions e2e tests. It plays a CRM that checks the signed identity of the caller,
and an echo endpoint. Every request is logged, so a test can check exactly what Metabase sent.

## Run

Node 22.18 or later runs the TypeScript directly. It has no install of its own: `jose` (identity tokens) resolves from the repository root `node_modules`.

```sh
npm start          # node src/server.ts, on http://127.0.0.1:4600
```

The e2e specs start it with the `startHttpActionsTestBackend` Cypress task, on port 4600 with the e2e JWT shared
secret, and stop it with `stopHttpActionsTestBackend`. Each test gets a fresh one, with an empty request log.

| Variable | Default | Purpose |
| --- | --- | --- |
| `PORT` | `4600` | port to listen on |
| `HOST` | `127.0.0.1` | use `0.0.0.0` when Metabase runs in Docker |
| `CRM_API_TOKEN` | `crm-test-token` | the Bearer token the CRM endpoints accept |
| `JWT_SHARED_SECRET` | `test-jwt-shared-secret` | must equal Metabase's `jwt-shared-secret`; verifies `X-Metabase-Identity` |
| `JWT_ATTRIBUTE_EMAIL`, `_FIRSTNAME`, `_LASTNAME`, `_GROUPS` | `email`, `first_name`, `last_name`, `groups` | the claim names, matching Metabase's `jwt-attribute-*` settings |
| `EXPECTED_AUDIENCE` | the request's hostname | the `aud` the identity token must carry |

## Endpoints

| Endpoint | What it's for |
| --- | --- |
| `POST /api/v2/deals/:dealId/discounts` | The discount request from the design's first example. Needs `Authorization: Bearer $CRM_API_TOKEN`. JSON body `{discount, reason?, priority?, requested_by?}`. `discount` must be a number: a string means a placeholder lost its type. Over 50 is 422 `{error: {message}}`. Over 15 is `pending_approval`, unless a valid identity is in the `Finance` group. 201 `{id, status, approved_by, source, ...}`. |
| `GET /api/v2/deals/:dealId?fields=name,amount` | a GET with a query and no body. Deals 1 to 999 exist; others are 404. |
| `ANY /echo/*` | Returns `{method, path, rawPath, query, rawQuery, headers, contentType, contentLength, bodyKind, body, rawBody, identity}`. Use it to check URL encoding, kept value types, body encodings, the default `Content-Type`, `Content-Length: 0` and masking. |
| `GET /__requests?limit=N`, `DELETE /__requests` | the request log, newest last, and clearing it |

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
| `echo_types.yaml` | parameter types, URL encoding, optional `[[...]]` blocks |
| `nested_error.yaml` | `error_message` paths |
| `get_deal.yaml` | a cached read of a deal, for an app's `useActionQuery` |
| `list_deal_activity.yaml` | a cached read of one page from the echo endpoint, for an app's `useActionInfiniteQuery` |
| `post_deal_update.yaml` | the built-in `slack/post_message` template, pointed at the echo endpoint by the `slack_echo_url` variable |
| `add_deal_tags.yaml` | a list parameter, sent as a repeated query key and as a JSON array |
