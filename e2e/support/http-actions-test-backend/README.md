# Metabase HTTP actions test backend

A fake 3rd-party backend for the HTTP actions e2e tests: a CRM that checks the signed identity of the caller, and an
echo endpoint. It logs every request, so a test can check exactly what Metabase sent.

It runs in the Cypress process: the e2e specs start a fresh one per test with the `startHttpActionsTestBackend` task,
on `http://127.0.0.1:4600` with the e2e JWT shared secret, and stop it with `stopHttpActionsTestBackend`.

| Endpoint | What it does |
| --- | --- |
| `POST /api/v2/deals/:dealId/discounts` | Needs `Authorization: Bearer crm-test-token`, and refuses an invalid `X-Metabase-Identity`. Deals 1 to 999 exist. A JSON `discount` that isn't a number (a placeholder lost its type) or is over 50 is 422 `{error: {message}}`. Over 15 is `pending_approval`, unless the identity's `groups` has `Finance`. 201 `{...body, id, deal_id, source, status, approved_by}`. |
| `GET /api/v2/deals/:dealId?fields=name,amount` | The same checks, and the deal's `fields`. |
| `ANY /echo/*` | The request as the log has it, and its `rawQuery`. |
| `GET /__requests` | The log, oldest first: `{method, path, query, headers, body, identity, status}` per request. `body` is the parsed JSON, `identity` `{status: "absent" \| "valid" \| "invalid", claims?, reason?}`. |

Metabase needs:
- `MB_HTTP_REQUEST_ALLOWED_NETWORKS=allow-all`, since the default blocks localhost. The e2e runner sets it.
- The CRM service, with its secret `crm_api_token` = `crm-test-token` with allowed origin `http://127.0.0.1:4600`, and
  its variable `crm_base_url` = `http://127.0.0.1:4600`. Use `127.0.0.1`, not `localhost`, which can resolve to `::1`.
- JWT SSO with the same shared secret, since the CRM service sends the user's identity (`sign_identity`) with every
  action's call.

`syncHttpActionsRepository` syncs the fixture repository `e2e/support/assets/data-apps/repositories/http-actions`: the
Deal desk app, the CRM service in `services/crm.yaml`, and the shared HTTP actions the app lists in its
`data_app.yaml` `allowed_actions`, at the data actions root (`collections/data_actions/`):
- `requestdiscount.yaml`: the signed identity, an idempotency key per submission, and the CRM's own refusal over 50
- `getdeal.yaml`, `listdealactivity.yaml`: reads that the CRM service keeps for five minutes, for an app's
  `useActionQuery` and `useActionInfiniteQuery`
- `postdealupdate.yaml`: an action of the built-in Slack service, pointed at the echo endpoint by the Slack service's
  `slack_api_url`
- `adddealtags.yaml`: a list parameter, sent as a repeated query key and as a JSON array

The app declares them in its `data_apps/deal-desk/src/metabase.actions.ts`, which `mb data-app generate-actions`
generates from those files: each action's entity id and the types of its parameters and result. A change to an
action's parameters or result needs the file generated again.

The specs give the group that views the app read access to the Data actions root, which holds the actions: a data
app runs a listed action only for a viewer who can read its collection.
