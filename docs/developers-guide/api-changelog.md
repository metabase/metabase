---
title: API changelog
summary: Breaking changes to the Metabase API, listed by release.
---

# Breaking changes to the API interface

## Metabase 0.67.0

- `PUT /api/table/:id`, `PUT /api/table`, and `POST /api/data-studio/table/edit` no longer accept `authoritative` for
  `data_authority`, and return `400 Bad Request` for it. A migration changes the existing `authoritative` tables:
  uploaded tables become `ingested`, and other tables become `unconfigured`. Responses no longer contain
  `authoritative`. Uploads are created as `ingested`. Table results from `GET /api/search` no longer contain
  `data_authority`.

- Actions have two new types, `http_action` and `http_action_provider`, for HTTP actions, which send a request to a
  third-party service and which data apps run. Creating, running and testing them needs the Data Apps premium feature;
  without it, those endpoints answer `402 Payment Required`.
  - Every action that the endpoints returning full actions return has the fields `http_action` and
    `http_action_provider`; `GET /api/action/public` doesn't return them. They are `null` except on an action of the
    type of the same name, where they hold its definition.
  - `POST /api/action` takes `{name, description, type: "http_action", http_action: {...}}` or
    `{name, description, type: "http_action_provider", http_action_provider: {...}}`. Only superusers create HTTP
    actions. The name starts with a letter, holds only letters, digits and underscores, and no other HTTP action has
    it, ignoring case. An HTTP action has no `collection_id`, `model_id`, `parameters`, `parameter_mappings` or
    `visualization_settings`; its `parameters` in responses are computed from its definition. An invalid definition
    is answered with `400` and an `errors` map from the path of each wrong part to what is wrong.
  - An `http_action_provider` must name a known template, or the answer is `400` with the error at
    `http_action_provider.template`; only a serialization import keeps an unknown one, whose `status` then says it is
    broken. It must only narrow the template's parameters (limits only tighten, enum `values` only shrink, `required`
    and `hidden` can't be turned off, `hidden` needs a `default`, the `default` of a parameter the template hides
    can't be set, and a `default` must fit its own limits and values),
    give a value to each required `config` entry, hold only literals and `{{env.*}}` in `config` values and bind only
    the provider's slots; its `parameters` in responses are computed from the definition its template resolves to.
    An `http_action` parameter's `default` must fit its own limits and values too.
  - `PUT /api/action/:id` replaces the `http_action` or `http_action_provider` map whole.
  - `GET /api/action` leaves HTTP actions out, unless `type` names an HTTP type. Only superusers read HTTP actions,
    there and with `GET /api/action/:id`, which also returns an archived HTTP action, while other archived actions
    stay `404`. A data app never reads them: `GET /api/action/:id` answers `403`.
  - Both return each HTTP action with `status: {status, reasons}`. `status` is `ok`, `needs-setup` when a secret or
    env value it uses isn't set (an env slot with a `default` counts as set) or it signs the user's identity and JWT
    SSO or the identity origins aren't set up, or `broken` when its template is unknown or doesn't resolve, its row
    holds no definition, or its definition was stored unchecked, by an import without the data apps feature, and
    doesn't pass the checks. `reasons` say what is missing or wrong. A call of a `broken` action answers `400`
    with the `error-code` `not-configured`.
  - `POST /api/action/:id/execute` runs an HTTP action only for a data app that lists it in its `allowed_actions`,
    called by a user who can open the app, or for a data app's dev preview that a superuser's API key authenticates
    and that names the action by its entity id, with no list. It answers `403` with the `error-code` `not-allowed`
    otherwise. The header `X-Metabase-Request-Id` is the call's idempotency key, which an action's request can send
    with `{{request.id}}`: the server uses it, per user, only when it is a UUID, and makes a new id for any other
    value and for a call without the header, as it does for a dev preview's call. Success is a `200` whose body holds
    only the result fields the action declares. An error's body is `{message, error-code, upstream-status?, errors?}`.
    The codes are `action-missing` (`404`) for an action the app lists, or the dev preview names, that is archived, no
    longer exists or has no HTTP type, `invalid-parameters` (`400`, with `errors` by parameter), `not-configured` and
    `host-not-allowed` (`400`),
    `upstream-rejected` (`400`), `upstream-unavailable`, `upstream-response-too-large` and
    `upstream-invalid-response` (`502`), `upstream-timeout` (`504`), and `too-many-requests` (`429`, with
    `Retry-After` of at least 1 second). A `429` answers a user who runs HTTP actions more than 120 times a minute, or whose calls that
    reach the third-party service, the ones not answered from a stored result, pass 60 a minute, each counted on
    each Metabase node on its own, so a refused caller can call again after each `Retry-After` delay. It also answers a
    call that reached the service when the service answered `429`: then it has `upstream-status` and the service's
    `Retry-After`, at most 300 seconds, or 30 when it sent none. For that long, every call of the action, by any
    user, that the same Metabase node gets is answered `429` with the seconds left in `Retry-After`, and isn't sent.
    An upstream `503` with `Retry-After` stays `502` `upstream-unavailable`, has the header too, and holds the action
    back the same way.
  - `POST /api/action/:id/execute` answers an HTTP action whose `response` declares `cache: {ttl_seconds}` from the
    result that a call with the same request stored on the same Metabase node, for up to `ttl_seconds`. Such an
    action's success answers `X-Metabase-Result-Age`, the seconds, rounded up, since the stored result's request was
    sent to the third-party service, `0` when this call sent it or got the result of a call made at the same time,
    `X-Metabase-Result-TTL`, the action's `ttl_seconds`, and `Cache-Status` (RFC 9211),
    for the cache `metabase-http-action`: `hit; ttl=<seconds left>`, or `fwd=miss` (`fwd=request` for a superuser's
    `fresh`) with `stored; ttl=<ttl_seconds>` unless the result is over 1 MiB, and `collapsed` for a call that got the
    result of another call made at the same time. An action without a cache answers none of them. The body takes two
    more keys, which other actions ignore: `fresh: true` skips the stored result and stores a new one when a
    superuser calls, and is ignored for anyone else; `read: true` marks a read hook's call, which is answered `400`
    with the `error-code` `not-cacheable` when the action doesn't cache, before anything runs. Errors are never
    stored. A call answered from a stored result has `cache_hit` true in its `query_execution` row.
  - `POST /api/action/execute` answers an ad-hoc HTTP action with `400` and the `error-code` `invalid-parameters`, and
    `POST /api/action/:id/public_link` answers an HTTP action with `400`.
  - The new `POST /api/ee/http-action/test` runs an HTTP action for a superuser, with `parameters`: the saved one with
    `action_id`, a draft, `action: {type, http_action}` or `action: {type, http_action_provider}`, or both, a draft of
    the saved action. A draft of a saved action runs as that action, so its audit row and `{{action.entity_id}}` name
    it. A draft is checked as a save would check it, but for its name, and is not saved. The answer is a `200` with
    `request: {method, url, headers, body}`, the request as sent, `response: {status, headers, body, truncated}`, the
    raw response when one arrived, and either `result`, the declared result fields, or
    `error: {message, error-code}` when the request failed. When a success status failed because a condition of the
    response's `failure_when` matched its body, `error` also has `failure-condition: {index, path}`, the condition's
    index in `failure_when` and its `path`; the execute endpoint's error never names it. The values of the secrets that
    the request uses, and of the `X-Metabase-Identity` header, are `***` everywhere in it. What stops the request from
    being built, such as invalid parameters or a secret that isn't set, is answered as an error of the endpoint. A
    data app can't call it: it answers `403`.
  - The new `GET /api/ee/http-action/template` lists, for superusers only, the providers of the templates that an
    action of type `http_action_provider` names as `provider/template`, such as `slack/post_message`. Each provider
    has `id`, `name`, `icon`, `secrets`, its secret slots `{slot, name, description, allowed_hosts}`, `env`, its env
    slots `{slot, name, description, default?}`, whose `default` is the API root used when the instance hasn't set the
    value, and `templates`. Each template has `id`, `name`, `description`, `config` and `parameters`, typed parameters
    as in an `http_action`, `request` and `response`, as in an `http_action` but with the request's `timeout_ms` and
    `sign_identity` on the template itself, where they are optional. A data app can't call it: it answers `403`.
    Without the data apps feature it answers `402`, for a non-superuser too.
  - The new `POST /api/ee/http-action/resolve` takes `action`, a draft or a saved action's map, as
    `{type, http_action}` or `{type, http_action_provider}`, and checks it as a save would, but for its name. It
    answers, for superusers only, `{http_action, env_defaults}`. `http_action` is the definition the action runs as:
    an `http_action`'s own, or the one a template action's template resolves to, which an action of type
    `http_action` may save as it is. `env_defaults` maps each env name that the definition reads, after the action's
    bindings, to its provider slot's default, which applies while the instance hasn't set it; it is empty for an
    `http_action`. An action that a save would refuse, including one with an unknown template, is a `400` whose
    `errors` map the path of each wrong part to what is wrong. A data app can't call it: it answers `403`. Without
    the data apps feature it answers `402`, for a non-superuser too.
  - The new `POST /api/ee/http-action/:id/cache/invalidate` clears, for superusers only, the result cache of the HTTP
    action with `id`, its id or entity id, on every node, and answers `{cache_invalidated_at}`: a result stored before
    that time isn't served again. An action that doesn't cache has nothing to clear and is answered the same way. Any
    other action, or one that doesn't exist, is a `404`. It works on an instance where remote sync keeps HTTP actions
    read-only. A data app can't call it: it answers `403`. Without the data apps feature it answers `402`, for a
    non-superuser too. The actions of `GET /api/action`, `GET /api/action/:id`, `POST /api/action` and
    `PUT /api/action/:id` have `cache_invalidated_at`, `null` until the action's cache is first cleared.
  - A dashcard can't hold an HTTP action: `PUT /api/dashboard/:id` answers a dashcard with the `action_id` of one with
    `400`, and a serialization import refuses it. The dashcards of `GET /api/dashboard/:id` have no `action` for one.
  - The new `/api/ee/http-request/secret` and `/api/ee/http-request/env` endpoints manage, for superusers only, the
    secrets and env values that HTTP actions name: `GET` lists them, `GET /:id` reads one, `POST` creates one,
    `PUT /:id` changes one and `DELETE /:id` deletes one. A secret's `value` is never returned. Its `allowed_hosts`, origins
    such as `https://api.example.com`, are where it may be sent, and a `PUT` that changes them needs the `value`
    again. Each item has `set: true` and `used_by`, the actions that name it, and a list ends with
    `{name, set: false, used_by}` for each name that actions use and no item has. A `used_by` item of an env value
    has `default` when the action's template gives one: the value the action falls back to while the env value isn't
    set.
  - The data apps of `GET /api/ee/apps`, `GET /api/ee/apps/:slug` and `PUT /api/ee/apps/:slug` have
    `allowed_actions` for superusers: the entity ids of the HTTP actions the app may call, sorted. The new
    `PUT /api/ee/apps/:slug/allowed-actions` takes `{entity_ids}` and replaces the list, for superusers only, and
    answers with the app. An id the list doesn't hold yet must name an HTTP action that isn't archived, or the answer
    is `400`; ids it already holds are kept as they are. It answers `403` under read-only remote sync and to a
    request from a data app.
  - `GET /api/ee/apps/generate/schema` takes `action-ids`, the entity ids of the HTTP actions to type, and answers
    `schemaVersion: 4`, with `httpActions`: each action's `entityId`, `name`, `parameters` and `result`. An id that
    names no HTTP action that isn't archived is skipped.
  - A data app whose `allowed_actions` names an action that doesn't exist, is archived, or isn't an HTTP action no
    longer opens. `GET /api/ee/apps/:slug` answers other users with `409` and the `error-code`
    `data-app-action-missing`, and `GET /api/ee/apps/:slug/bundle` answers everyone that way, also for a matching
    `If-None-Match`; for superusers its body also has `missing-action-ids`. Superusers still read the app: the data
    apps of `GET /api/ee/apps`, `GET /api/ee/apps/:slug` and `PUT /api/ee/apps/:slug` have `missing_actions` for
    them, those of the entity ids in `allowed_actions` that name no live HTTP action, sorted.

- `POST /api/action/:id/execute`, `POST /api/action/execute` and
  `POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/execute` answer a parameter value that is an object, or a
  list that holds a list or an object, with `400`, the `error-code` `invalid-parameters` and `errors` by parameter,
  for every action type, and don't run the action. `POST /api/public/action/:uuid/execute` and
  `POST /api/public/dashboard/:uuid/dashcard/:dashcard-id/execute` answer such a value with `400`. Before, these
  endpoints dropped the value and ran the action without it.

- A `429` from `POST /api/frontend-errors`, `POST /api/analytics-proxy`, `POST /api/metaplow-proxy/send`,
  `POST /oauth/register` or `POST /oauth/authorize/decision` has a `Retry-After` of at least `1`. It answered `0`
  in the last half second of a wait.

## Metabase 0.66.0

- Transform jobs have `can_execute` in place of `can_query` in the responses of `GET /api/transform-job`,
  `GET /api/transform-job/:job-id`, `POST /api/transform-job` and `PUT /api/transform-job/:job-id`. It is `true` when
  the user can read the job, the job has tags, and the request is not in a remote sync worktree.
  `POST /api/transform-job/:job-id/run` returns `403 Forbidden` when `can_execute` is `false`; before, a job without
  tags returned `202 Accepted` with a `null` `job_run_id`. `POST /api/transform-job/:job-id/runs/:run-id/cancel`
  returns `403 Forbidden` in a remote sync worktree, and `DELETE /api/transform/:id/table` returns `400 Bad Request`
  there.

- `GET /api/card/:id` no longer accepts the query parameter `legacy-mbql`. The endpoint ignores it, and always
  returns the Card's `dataset_query` as MBQL 5. Before, `?legacy-mbql=true` returned the query as MBQL 4 (legacy
  MBQL).

- The Security Center advisory endpoints moved under `/api/ee/security-center/advisories`: `GET /api/ee/security-center`
  is now `GET /api/ee/security-center/advisories`, and `POST /api/ee/security-center/:advisory-id/acknowledge`,
  `POST /api/ee/security-center/acknowledge`, `POST /api/ee/security-center/sync` and
  `POST /api/ee/security-center/test-notification` take the same `/advisories` prefix. The old paths return
  `404 Not Found`. Request and response bodies are unchanged.

- The `GET` endpoints under `/api/ee/content-diagnostics` that return findings, for example
  `GET /api/ee/content-diagnostics/stale`, now return `can_write_entity` in each finding. This field replaces
  `can_write`. The value did not change. It shows if the user can write to the entity of the finding. If the value is
  `true`, the user can move the entity to the trash. A user can dismiss a finding that they can see, also when the
  value is `false`.

- Tables no longer have `collection_id` and `is_published` in the responses of the endpoints that return them, such
  as `GET /api/table`, `GET /api/table/:id`, `GET /api/table/:id/query_metadata` and
  `GET /api/database/:id/schema/:schema`. A published table has the collection it is published into as `collection`,
  and a table that isn't published has `collection: null`. Search results and collection items keep both fields.

- Tables no longer have `visibility_type`. The endpoints that return tables, such as `GET /api/table`,
  `GET /api/table/:id` and `GET /api/database/:id/metadata`, leave it out, and a table is hidden when its `data_layer`
  is `hidden`. `PUT /api/table/:id` and `PUT /api/table` no longer accept `visibility_type`: send
  `data_layer: "hidden"` to hide a table and `data_layer: "internal"` to show it. Requests can no longer set
  `data_layer` to `null`, and responses always hold a value. `GET /api/table` no longer accepts the query parameter
  `visibility-type`; use `data-layer`. The table nodes of `GET /api/ee/erd` have `data_layer` in place of
  `visibility_type`.

- Tables no longer have `transform_id` in the responses of the endpoints that return them, such as `GET /api/table`
  and `GET /api/table/:id`. The transform that writes to a table is the hydrated `transform` of the table, and a
  transform names its table as `target_table_id`.

- `POST /api/transform/:id/run-dag`, `POST /api/transform/:id/cancel`, `POST /api/transform/:id/reset-checkpoint`,
  `POST /api/transform-dag-run/:run-id/cancel`, `POST /api/transform-job/:job-id/run` and
  `POST /api/transform-job/:job-id/runs/:run-id/cancel` need read access to the transform or job, as
  `POST /api/transform/:id/run` does, instead of write access. They also work on an instance where remote sync keeps
  synced content read-only.

- `POST /api/database` and `PUT /api/database/:id` no longer accept `provider_name`. Metabase derives it from the
  engine and the host, and ignores a value in the request.

- `POST /api/metabot/agent-streaming` ignores `context.first_day_of_week`. Metabot reads the first day of the week
  from the `start-of-week` setting, which queries use to group by week. Before, Metabot used the value in the request,
  or "Sunday" when the request did not have the key. The request still accepts the key.

- `PUT /api/database/:id` on the Sample Database answers `403 Forbidden` instead of `400 Bad Request`.

- `POST /api/ee/transform-test`, `PUT /api/ee/transform-test/:id` and `POST /api/ee/transform-test/:id/run` refuse a
  test whose input, given as rows, lacks a column that the transform's query reads from the input's table, with `400`
  and the `error-code` `transform-test.missing-input-columns`; the response's `columns` names the missing columns of
  each table. Such a test could be saved before, and every run of it failed with `422` and
  `transform-test.transform-failed`. Only the columns that the SQL parser places on one table are checked. The columns
  of tables that Metabase hides, and the columns marked sensitive or retired, are not checked. On a database that keeps
  the case of column names, a declared name that differs from the table's only in case is missing.

- The Agent API (`/api/agent`) is deprecated and will be removed in Metabase 67. Use the MCP server for your agents
  instead. The Agent API is now off by default: every endpoint answers `403 Forbidden` until an admin turns it on in
  **Admin > AI > MCP**, or the instance starts with `MB_DEPRECATED_AGENT_API_ENABLED=true`.

- The setting `agent-api-enabled?`, which turned the Agent API on and off, no longer has an effect, with no
  deprecation period. Its value does not carry over: an instance that had the Agent API on has it off after the
  upgrade. To turn the Agent API on, use the opt-in described above, the setting `deprecated-agent-api-enabled?`.
  The old setting stays defined as a stub, so that a client, a config file or a serialization export that still
  holds it does not fail.
  - `GET /api/session/properties` and `GET /api/setting` no longer return `agent-api-enabled?`.
  - `PUT /api/setting/:key` with the key `agent-api-enabled?`, and `PUT /api/setting` with that key, still answer
    an admin with `204 No Content`. They store nothing, and the server log says to use
    `deprecated-agent-api-enabled?`.
  - `GET /api/setting/:key` with the key `agent-api-enabled?` answers an admin with `410 Gone` and the
    removal message, and any other user with `403 Forbidden`.
  - The environment variable `MB_AGENT_API_ENABLED` is ignored. An `agent-api-enabled?` key in a config file stores
    nothing and logs the same message. An instance that held the Agent API off with `MB_AGENT_API_ENABLED=false`
    holds it off with `MB_DEPRECATED_AGENT_API_ENABLED=false` instead: the environment variable takes precedence
    over the value that an admin sets.
  - A serialization export no longer lists `agent-api-enabled?`. An export made by Metabase 65 lists it and still
    imports; the key has no effect.

- `GET /api/ee/workspace-instance/current` returns `{"data": {"databases": [{"database_id", "schema"}]}}`, one entry for
  each database that has a `database-workspace-schema`. It no longer returns `name`, `can_write`, or each database's
  `input_schemas` and `output`. `POST /api/ee/workspace-instance/current` takes and returns the same
  `{"databases": [{"database_id", "schema"}]}` shape, and refuses the old body with `400`. `POST` and
  `DELETE /current` no longer return `400` on an instance that `config.yml` set up; `DELETE /current` returns `400`
  while `MB_WORKSPACES_ENABLED=true`, and `POST /current` while `MB_WORKSPACES_ENABLED=false`. While
  `MB_WORKSPACES_ENABLED` is set, `POST /current` and `PUT /api/database/:id` return `400` for a request that would
  change a database's `database-workspace-schema`. The
  `instance-workspace` setting and `MB_INSTANCE_WORKSPACE` are replaced by the `workspaces-enabled` setting and each
  database's `database-workspace-schema`; Metabase translates an old value into them at startup.

- `POST /api/ee/transform-test/run`, which ran a transform test that wasn't saved, has been removed. Save the test and
  run it with `POST /api/ee/transform-test/:id/run`.

- `POST /api/ee/remote-sync/create-branch` has been removed. `POST /api/ee/remote-sync/stash` creates the branch
  `new_branch` at the version of the last sync, pushes the synced content of the instance to it and syncs with it.

- The items of `GET /api/ee/remote-sync/dirty` are closed maps with `id`, `name`, `model` and `sync_status`, and, when
  they apply, `collection` (the collection the change is in, with its `effective_ancestors`) and `parent` (the entity the
  change shows within, such as the table of a segment). They no longer have `collection_id`, `created_at`, `updated_at`,
  `authority_level`, `display`, `query_type`, `description`, `table_id`, `table_name` or `card_id`.

- `POST /api/revision/revert` with `entity` `transform-test` needs the Transforms Testing premium feature, as the
  `/api/ee/transform-test` endpoints do. Without it, it returns `402 Payment Required`. The revision history endpoints
  `GET /api/revision?entity=transform-test` and `GET /api/revision/transform-test/:id` do not need it.

- `POST /api/revision/revert` with `entity` `transform-test` refuses a revert that an edit of the test to the same
  state, `PUT /api/ee/transform-test/:id`, would refuse, with the status and `error-code` of that edit's refusal, such
  as `400` and `transform-test.missing-input-columns`. Only a revert that changes the test's transform, inputs,
  expectations or `now` is checked; a revert that changes only its name or description is not. Such a revert
  succeeded before.

- Data apps name their slug and their display name as their `data_app.yaml` does: `slug` holds the slug that
  `name` held, and `name` holds the display name that `display_name` held. The `/api/ee/apps` endpoints return `slug` and
  `name`, and a data app node of the dependency endpoints has `slug` and `name`.

- `POST /api/ee/transform-test/:id/run` answers a query under test that fails to run with the `error-code`
  `transform-test.query-failed` in place of `transform-test.transform-failed`. The status stays `422`.

- `POST /api/ee/transform-test/:id/run` answers a query under test whose output has two columns of one name with the
  `error-code` `transform-test.duplicate-output-columns` in place of `transform-test.query-failed`. The status stays
  `422`. On a database that ignores case in column names (MySQL, MariaDB, SQL Server, Redshift), two names that differ
  only in case are one name.

- `GET /api/ee/transform-test/:id/run` has been removed. List the runs of a transform test with
  `GET /api/ee/data-test-run?test-type=transform&test-id=:id`, which takes the same `statuses`, `start-time`,
  `end-time`, `limit` and `offset` parameters. Without `test-id`, it needs Data Studio access and lists the runs of
  every test of the type that the caller can read. Runs of a test that was deleted are not listed. A run, and
  `last_run` in the transform test responses, has `test_type` and `test_id` in place of `transform_test_id`. Deleting
  a test through Metabase sets `test_id` to `null` on its runs. A delete outside Metabase (raw SQL, a database cascade)
  leaves a `test_id` that names no test. A run belongs to a test only if the test exists and was created no later than
  the run started, so such a run is never listed or returned as `last_run`.

- `POST /api/ee/transform-test/:id/run` needs native query access to the transform's source database, as well as
  read access to the test and its transform. Users without native query access get `403 Forbidden`.

- Field filter (`dimension`) and time grouping (`temporal-unit`) template tags of native queries carry the Field ID
  they map to in `field-id` instead of a `dimension` field reference. Queries returned by the API use `field-id`.
  Queries sent with `dimension` are still accepted and converted to `field-id`.

- `GET /api/table/card__:id/query_metadata` and `GET /api/table/card__:id/fks` have been removed. Use
  `GET /api/card/:id` and `GET /api/card/:id/query_metadata` for a card's columns and dependent metadata.

- `GET /api/card/:id/query_metadata`, `GET /api/dashboard/:id/query_metadata`, `POST /api/dataset/query_metadata`
  and the x-ray `query_metadata` endpoints no longer return a `card__<id>` "virtual" table in `tables` for each source
  card. They return the source cards themselves in a new `cards` list instead, and in `tables` the tables of the
  cards' columns and the tables their foreign keys point to, as they do for a source table.

- The `can-write-metadata` query parameter of `GET /api/database`, `GET /api/database/:id/schemas`,
  `GET /api/database/:id/schema/:schema` and `GET /api/database/:id/schema/`, and the `can-write` query parameter of
  `GET /api/table`, have been removed and are ignored. To list only what the current user can edit the data model of,
  pass `include_editable_data_model=true` to the database endpoints and `include-editable-data-model=true` to
  `GET /api/table` instead.

- `GET /api/database/:id/metadata?include_hidden=true` no longer returns fields whose visibility is "Do not include"
  (`sensitive`). Pass the new `include_sensitive_fields=true` to get them, for tables whose data model the current user
  can edit, as with `GET /api/table/:id/query_metadata`.

- `POST /api/ee/serialization/export` accepts a `dirname` of 1-255 characters from `A-Z a-z 0-9 _ - . %`
  that does not start with `.` or `-`. Other values get `400 Bad Request`.

- `PUT /api/field/:id` no longer accepts `nfc_path`, which only sync sets, and answers `null` for `has_field_values`,
  `display_name`, `visibility_type` or `json_unfolding` with `400 Bad Request`. Leave a key out to keep its value.
  `PUT /api/table/:id`, `PUT /api/table` and the Data Studio bulk table edit answer `data_authority: null` the same
  way.

- `PUT /api/collection/:id` with `{"archived": true}` answers `400 Bad Request` for a collection in the `transforms`
  namespace (a transforms folder). Unarchiving a transforms folder still works.

- New `DELETE /api/transform/collection/:id` deletes a transforms folder, its subfolders and every transform in them.
  It keeps the output tables of the transforms. With `delete-tables=true`, it drops the output tables too.

- `POST /api/pulse` and `PUT /api/pulse/:id` answer `collection_id` and `collection_position` on a dashboard
  subscription with `400 Bad Request` when they do not fit the dashboard. A dashboard subscription is always in its
  dashboard's collection, and it has no collection position. `POST` accepts a `collection_id` that is absent, `null`
  or equal to the dashboard's collection, and no `collection_position`. `PUT` accepts values equal to the stored
  ones. In 0.65, `POST` asked for write access to a non-nil `collection_id` and answered `403` without it. With that
  access, it saved the subscription in that collection. It stored a `collection_position` for any caller who passed
  these checks. `PUT` accepted a new `collection_position`.

- The `collection_preview` card property has been removed.
  - The following endpoints no longer return `collection_preview` in response objects:
    - `GET /api/card`
    - `GET /api/card/:id`
    - `GET /api/collection/:id/items`
    - `GET /api/collection/root/items`
    - `GET /api/dashboard/:id/items`
    - `GET /api/ee/library`
    - `GET /api/ee/stale/:id`
  - The following endpoints ignore `collection_preview` in request bodies:
    - `POST /api/card`
    - `PUT /api/card/:id`
    - `POST /api/card/:id/query`
  - A metric requested from `POST /api/card/:id/query` with `collection_preview: true` now runs with its saved
    breakouts, as it does without the flag, instead of returning a single aggregated value.

- The sandbox host used by custom visualizations and data apps is now at
  `GET /api/ee/browser-sandboxing/sandbox-host`, replacing `GET /api/ee/custom-viz-plugin/sandbox-host`.

- `POST /api/notification/unsubscribe/undo` and `POST /api/pulse/unsubscribe/undo` require the `undo_token`
  from the corresponding successful unsubscribe response. Send that token within five minutes. The email
  link's `hash` can still be used to unsubscribe.

## Metabase 0.65.0

- `POST /api/transform` and `PUT /api/transform/:id` answer a target table that already exists with
  `409 Conflict` instead of `403 Forbidden`. The message, "A table with that name already exists.", is unchanged.
  `403` remains the answer when the user lacks permission.

## Metabase 0.64.0

- `POST /api/slack/bug-report` now requires bug reporting to be enabled (`MB_BUG_REPORTING_ENABLED`).
  `diagnosticInfo.reporter` is now a boolean: `true` attributes the report to the authenticated user, `false` (or
  omitting it) submits the report anonymously. The previous `{ "name": ..., "email": ... }` object is still accepted
  and treated as `true`; the name and email in it are ignored. The request body is validated against a fixed set of
  keys; undeclared keys are dropped. This change is
  backported to 0.58 and later; see the per-version entries below.

- Self-hosted environments must now explicitly enable transforms before beginning to use them via the API. Admins can enable transforms in Data Studio or by setting the MB_TRANSFORMS_ENABLED environment variable to true.

- The endpoints that fetch prefill values for action forms have been converted from GET to POST so that parameter values are sent in the JSON request body instead of the URL query string. `parameters` is now a JSON object in the request body rather than a JSON-encoded query-string parameter:

  - `GET /api/action/:action-id/execute` has been replaced by `POST /api/action/:action-id/execute/values`.
  - `GET /api/dashboard/:dashboard-id/dashcard/:dashcard-id/execute` has been replaced by
    `POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/execute/values`.
  - `GET /api/public/dashboard/:uuid/dashcard/:dashcard-id/execute` has been replaced by
    `POST /api/public/dashboard/:uuid/dashcard/:dashcard-id/execute/values`.

  The GET variants have been removed without a deprecation period.

- `PUT /api/notification/:id` now identifies the notification by the URL only. An `id` in the request body (and a
  `payload.id`) is ignored instead of being used to target a different notification. Previously, a body `id` that
  didn't match the URL deleted and recreated the notification.

- `POST /api/notification/:id/send` requires write access to the notification instead of read access. Only the
  notification's creator or an admin can send it, and with advanced permissions enabled the creator also needs the
  Subscriptions and Alerts application permission.

- `POST /api/notification`, `PUT /api/notification/:id`, and `POST /api/notification/send` apply channel permissions
  to inline handler definitions. A handler that carries an inline `channel` (instead of a `channel_id`) requires
  permission to create channels. A handler that attaches, replaces, or removes a `template` requires permission to
  write channel templates.

- `POST /api/notification/send` validates the request body with the same schema as `POST /api/notification`. `id`,
  `payload_id`, and other ids of saved rows are no longer part of the accepted body, since the notification being
  sent is never saved.

- `POST /api/action` and `PUT /api/action/:id` return a 403 when the action's `dataset_query` is a native query and
  the caller doesn't have native query permission on the target database. This matches what the Metabase UI already
  required.

- `POST /api/pulse/test` requires the Subscriptions and Alerts application permission.

- `GET /api/transform/run/:run-id` requires read access to the run's transform. Runs whose transform has been deleted
  are only visible to admins. Previously, the endpoint only checked that the run existed.

- Creating or updating a transform checks query permissions on every table and saved question referenced by the
  transform's source query, not only the source database. Requests that used to succeed can now return a 403.

- `GET /api/ee/tenant` and `GET /api/ee/tenant/:id` only include `member_count` and `attributes` for admins. Other
  people get `id`, `name`, `slug`, `is_active`, and `tenant_collection_id`.

- Pulse and subscription recipient lists are scoped by tenancy for everyone who isn't an admin: people in a tenant see
  only recipients in their own tenant, and internal people see only other internal people. `GET /api/pulse/form_input`
  no longer includes the Slack channel list for people in a tenant.

- `PUT /api/dashboard/:id` returns a 400 when a link card's entity id or a click behavior's target id isn't an
  integer. Previously, these values were stored as-is.

- Unauthenticated requests to `PUT /api/email`, `DELETE /api/email`, and `POST /api/email/test` return a 401 instead
  of a 403. The endpoints are now mounted behind the same authentication middleware as the other admin routes.

## Metabase 0.63.15

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.62.18

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.61.20

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.61.0

- `POST /api/metabot/describe/card` and `POST /api/metabot/describe/dashboard/:id` have been removed. These endpoints
  provided LLM-powered autodescription of cards and dashboards using the legacy OpenAI client. This functionality has
  been superseded by the Metabot agent.

## Metabase 0.60.26

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.59.30

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.58.32

- `POST /api/slack/bug-report`: `diagnosticInfo.reporter` is now a boolean and bug reporting must be enabled. See the
  0.64.0 entry.

## Metabase 0.57.0

- MBQL queries (in Cards and elsewhere) are now serialized as MBQL 5 as opposed to MBQL 4 (aka legacy MBQL) in the
  application database and in REST API responses. While we do not officially support editing or introspection of MBQL
  via the REST API (please treat it as an opaque object), to support existing usages the `GET /api/card/:id` endpoint
  can return the Card `dataset_query` as MBQL 4 if you include the query parameter `?legacy-mbql=true`.

## Metabase 0.56.13

- `/api/collection/graph` endpoints now no longer return 'none' permissions in the returned graph. Missing fields in
  between group ids and collection id indicate that the group provides no permissions for the collection. For
  example, what was returned in versions before 0.56.13:
  ```json
  {
    "revision": 2,
    "groups": { "1": { "root": "write", "1": "read", "2": "none" } }
  }
  ```
  becomes:
  ```json
  { "revision": 2, "groups": { "1": { "root": "write", "1": "read" } } }
  ```
  in versions 0.56.13 and up.

## Metabase 0.55.0

- `POST /api/card/from-csv` has been renamed to `POST /api/upload/csv`.

- `GET /api/util/stats` has been renamed to `GET /api/analytics/anonymous-stats`.

- `GET /api/util/bug_report_details` has been renamed to `GET /api/bug-reporting/details`.

- `POST /api/util/product-feedback` has been renamed to `POST /api/product-feedback`.

- `POST /api/util/entity_id` has been renamed to `POST /api/eid-translation/translate`.

- `POST /api/util/password_check` has been renamed to `POST /api/session/password-check`.

- `GET /api/util/logs` has been renamed to `GET /api/logger/logs`.

- `GET /api/util/openapi` has been removed; you can use `GET /api/docs/openapi.json` instead, which does the same
  thing.

- `GET /api/util/diagnostic_info/connection_pool_info` has been renamed to `GET
/api/bug-reporting/connection-pool-details`.

## Metabase 0.54.0

- The alert system has been migrated from the legacy pulse infrastructure to the new notification system. This migration includes the following changes:

  - The majority of `/api/alert` endpoints have been removed in favor of the new `/api/notification` endpoints. For backward compatibility, these endpoints will remain available until the next release:

    - `GET /api/alert`
    - `GET /api/alert/:id`
    - `DELETE /api/alert/:id/subscription`

  - Developers should migrate to using the `/api/notification` endpoints. For reference:
    - An overview of the new notification system can be found at `src/metabase/notification/README.md`
    - Notification API documentation at `{{YOUR_URL}}/api/docs/#tag/apinotification`
    - Interactive API documentation available at `/api/docs` endpoint

## Metabase 0.53.0

- `POST /api/card/:card-id/query/:export-format`

  Previously, request parameters (parameters, pivot-results?, and format-rows?) could be sent via query parameters or
  as application/x-www-form-urlencoded form content. In Metabase 0.53.0, parameters must be sent as either:

  - application/x-www-form-urlencoded form content
  - JSON-encoded in the request body

  Sending parameters as query parameters in the URL is no longer supported.

## Metabase 0.52.0

- `POST /api/user/:id/send_invite` has been removed.
- `GET /:id/fields` now includes the Table ID.

- APIs under `/api/pulse` and `/api/alert` will be removed in a future version as we're transitioning to a new architecture.

## Metabase 0.51.0

- `GET /api/dashboard/:id/query_metadata`

  New endpoint that combines responses for `/api/field/:id`, `/api/database/:id`, and `/api/table/:id/query_metadata`.
  This should drastically cut down on the required number of requests to display a card.

- `GET /api/card/:id/query_metadata`

  New endpoint that combines responses for `/api/field/:id`, `/api/database/:id`, and `/api/table/:id/query_metadata`.
  This should drastically cut down on the required number of requests to display a dashboard.

- `/api/legacy-metric`

  The `/api/legacy-metric` endpoints have been removed.

- `POST /api/session/pulse/unsubscribe` and `POST /api/session/pulse/unsubscribe/undo` have been moved to `POST /api/pulse/unsubscribe` and `POST /api/pulse/unsubscribe/undo` respectively.

## Metabase 0.50.0

- `GET /api/collection/tree` and `GET /api/collection/:id/items`
  These API endpoints will always return official collections first, before other items in the collection.

- `PUT /api/dashboard/:id`, `PUT /api/card/:id`, and `PUT /api/collection/:id`

  When setting `archived` to `true`, the Dashboard, Card, or Collection will be automatically moved to the Trash
  collection, a special collection that holds all archived items.

  When setting `archived` to `false`, you may optionally also provide a `collection_id` (for Dashboards or Cards) or a
  `parent_id` (for Collections). In this case, the entity will be re-parented to the specified Collection when it is
  moved from the Trash. If a new `collection_id` or `parent_id` is not provided, the entity will be moved back to its
  original location if possible. If this is impossible (for example, the original location is also in the Trash) an
  error will occur.

- `/api/metric`

  The `/api/metric` endpoints have been renamed to `/api/legacy-metric`. The new metrics use the `/api/card` endpoints.

- `GET /api/permissions/graph` and `PUT /api/permissions/graph`

  The `data` key has been removed from the permissions graph. The `data` key has been replaced with two new keys: `view-data` and `create-queries`.
  Valid permission values for `view-data` are `unrestricted`, `blocked`, `sandboxed` or `restricted`. Valid permission values
  for `create-queries` are `query-builder-and-native`, `query-builder`, and `no`.

  If you're scripting permissions, you'll need to update your scripts to reflect these breaking changes to the `/api/permissions/graph` endpoints. For more about the new data permissions of View data and Create queries, see our docs on [data permissions](../permissions/data.md). And here's a page that [talks about the change (and why we did it)](../permissions/no-self-service-deprecation.md).

- `GET /api/transform/:db-id/:schema/:transform-name`, which hasn't been used internally by Metabase for ages, has
  been removed.

- `POST /api/user/:id/send_invite` is deprecated and will be removed in the next version.

## Metabase 0.49.5

NOTE: These endpoint changes were added in 0.49.3, and a bug in `GET /api/embed/card/:token/query/:export-format` was fixed in 0.49.5.

- `POST /api/card/:card-id/query/:export-format`
- `POST /api/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query/:export-format`
- `POST /api/dataset/:export-format`
- `GET /api/embed/card/:token/query/:export-format`
- `GET /api/embed/dashboard/:token/dashcard/:dashcard-id/card/:card-id/:export-format`

  The above endpoints now accept the `format_rows` query parameter. It is an optional boolean parameter that will default to `true` if not included in the request.
  When `format_rows` is `true`, the export will have formatting applied such that the values match what they appear as in the app.
  When `format_rows` is `false`, formatting is not applied and exports will behave as they did before 0.49.0.

  The value of `format_rows` has no effect when exporting xlsx files.

## Metabase 0.49.0

- `POST /api/card` and `PUT /api/card/:id`

  The `dataset` key is deprecated and will be removed in a future version, most likely 50. In its place we have added a new key: `type` which is equivalent in that it distinguishes Models from Questions. `type="model"` is equivalent to `dataset=true` and `type="question"` is equivalent to `dataset=false`.

- all endpoints that return data (e.g. exports in JSON, XLSX, CSV, endpoints that end in "/query")

  Starting from v49, we respond to the API calls with values formatted according to the instance localization options
