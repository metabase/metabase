# Metabase HTTP actions test backend

A fake 3rd-party backend for the HTTP actions e2e tests: a CRM that checks the signed identity of the caller, and an
echo endpoint. It logs every request, so a test can check exactly what Metabase sent.

Node 22.18 or later runs `server.ts` as it is, and `jose` resolves from the repository root `node_modules`:
`npm start` listens on `http://127.0.0.1:4600`. `PORT`, `HOST` (`0.0.0.0` when Metabase runs in Docker) and
`JWT_SHARED_SECRET` (default `test-jwt-shared-secret`, Metabase's `jwt-shared-secret`) change that. The e2e specs start
a fresh one per test with the `startHttpActionsTestBackend` task, on port 4600 with the e2e JWT shared secret.

| Endpoint | What it does |
| --- | --- |
| `POST /api/v2/deals/:dealId/discounts` | Needs `Authorization: Bearer crm-test-token`, and refuses an invalid `X-Metabase-Identity`. Deals 1 to 999 exist. A JSON `discount` that isn't a number (a placeholder lost its type) or is over 50 is 422 `{error: {message}}`. Over 15 is `pending_approval`, unless the identity's `groups` has `Finance`. 201 `{...body, id, deal_id, source, status, approved_by}`. |
| `GET /api/v2/deals/:dealId?fields=name,amount` | The same checks, and the deal's `fields`. |
| `ANY /echo/*` | The request as the log has it, and its `rawQuery`. |
| `GET /__requests` | The log, oldest first: `{method, path, query, headers, body, identity, status}` per request. `body` is the parsed JSON, `identity` `{status: "absent" \| "valid" \| "invalid", claims?, reason?}`. |

Metabase needs:
- `MB_HTTP_REQUEST_ALLOWED_NETWORKS=allow-all`, since the default blocks localhost. The e2e runner sets it.
- Secret `crm_api_token` = `crm-test-token` with allowed origin `http://127.0.0.1:4600`, and env value `crm_base_url` =
  `http://127.0.0.1:4600`. Use `127.0.0.1`, not `localhost`, which can resolve to `::1`.
- For `sign_identity`: JWT SSO with the same shared secret, and `http://127.0.0.1:4600` in
  `http-request-identity-allowed-origins`.

`actions/` holds HTTP actions that call it:
- `request_discount.yaml`: the signed identity, an idempotency key per submission, and the CRM's own refusal over 50
- `get_deal.yaml`, `list_deal_activity.yaml`: cached reads, for an app's `useActionQuery` and `useActionInfiniteQuery`
- `post_deal_update.yaml`: the built-in `slack/post_message` template, pointed at the echo endpoint by `slack_echo_url`
- `add_deal_tags.yaml`: a list parameter, sent as a repeated query key and as a JSON array
