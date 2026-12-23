---
title: API changelog
summary: Breaking changes to the Metabase API, listed by release.
nav: false
---

# Breaking changes to the API interface

## Metabase 0.67.0

- Card, transform, segment and measure tests are no longer refused because of how a database's connections are set up.
  `POST /api/ee/<type>-test`, `PUT /api/ee/<type>-test/:id`, `POST /api/revision/revert` and
  `POST /api/ee/<type>-test/:id/run`, where `<type>` is `transform`, `card`, `segment` or `measure`, no longer answer
  `422` with `<type>-test.shared-write-login`, `<type>-test.writable-default-login` or
  `<type>-test.privilege-check-failed`, and no longer query the warehouse for the default login's table privileges.
  `database_refusal` on `GET /api/ee/<type>-test` and `GET /api/ee/<type>-test/:id` is no longer set for a database
  with no writable connection of its own, so `can_run` is no longer `false` for that reason. Neither key ever reported
  the other two refusals. `POST /api/ee/test-suite/:id/run` no longer reports a member of these types as `refused` with
  these codes. The refusal of a database that uses database routing stays. Action tests keep all of these refusals.
  The same endpoints refuse a card or transform test whose tested SQL holds a top-level statement that changes the
  database, such as `CREATE`, `DROP`, `INSERT`, `UPDATE`, `DELETE`, `ALTER` or `TRUNCATE`, with `400` and
  `<type>-test.modifying-statement`; the response names the statements under `statements`. Such a test was accepted
  before. On a database where any group has a connection impersonation policy, they also refuse a test by a user who is
  not an admin when the SQL of an input or an expectation is not one `SELECT` that Metabase can check, as that user's
  native queries there must be, with `403` and `<type>-test.impersonation-statement`; `<type>` here includes `action`.
  This change is backported to 0.66; see the 0.66.4 entry below.

- Users with Settings access who are not admins can no longer read or write the following settings through the
  settings API. `PUT /api/setting/:key`, `PUT /api/setting`, and `GET /api/setting/:key` return `403 Forbidden` for
  these settings, and `GET /api/setting` no longer lists them. Only admins can write them. Clients that manage these
  settings must use an admin's credentials. This change is backported to 0.58, 0.64, 0.65, and 0.66; see the
  per-version entries below.
  - `enable-password-login`
  - `google-auth-client-id`
  - `google-auth-enabled`
  - `ldap-enabled`
  - `mfa-enforcement`
  - `mfa-requirement-deadline`
  - `session-cookie-samesite`
  - `session-cookies`

- `GET /api/session/properties` no longer returns `mfa-enforcement` or `mfa-requirement-deadline` without a session,
  and no longer returns `session-cookie-samesite` to users with Settings access who are not admins. Clients that read
  the MFA settings must send a session; clients that read `session-cookie-samesite` must use an admin's credentials.
  This change is backported to 0.58, 0.64, 0.65, and 0.66; see the per-version entries below.

- With password login disabled, `POST /api/session` answers every password login, with a right or a wrong password,
  with `401 Unauthorized` and `errors.password` "did not match, or password login is disabled". This change is
  backported to 0.58, 0.64, 0.65, and 0.66; see the per-version entries below.

- The Agent API is removed. Every endpoint under `/api/agent`, `/api/agent/v1/*` and `/api/agent/v2/*`, returns
  `404 Not Found`. Use the MCP server at `/api/metabase-mcp` instead. The settings `deprecated-agent-api-enabled?` and
  `agent-api-enabled?` are removed: `GET /api/session/properties` no longer returns `deprecated-agent-api-enabled?`,
  `GET` and `PUT /api/setting/:key` treat both keys as unknown settings, and the env vars
  `MB_DEPRECATED_AGENT_API_ENABLED` and `MB_AGENT_API_ENABLED` have no effect.

  A serialization export made by Metabase 66 lists `deprecated-agent-api-enabled?`, and one made by Metabase 65 lists
  `agent-api-enabled?`. Its import stores the content and then fails with "Unknown setting". Remove the line from
  `settings.yaml`, or import with `continue_on_error`.

- The OAuth server no longer advertises the scopes of the Agent API endpoints, for example `agent:search` and
  `agent:question:create`, in `scopes_supported`. No endpoint accepts these scopes. A client registration or token
  from before 0.67 that holds one stays valid, and the scope gives no access.

  `GET /oauth/authorize` now drops a requested scope that the client may not request, and continues with the other
  scopes. Before, it returned `invalid_scope` for the whole request. So a client that still names an Agent API scope
  next to an MCP scope reaches the consent page for the MCP scope. A request in which the client may request none of
  the scopes still gets `invalid_scope`.

  Eleven of the Agent API scopes are no longer registered scopes: `agent:query`, `agent:query:construct`,
  `agent:query:execute`, `agent:sql:construct`, `agent:sql:execute`, `agent:question:update`,
  `agent:question:execute`, `agent:metric:create`, `agent:metric:update`, `agent:dashboard:update` and
  `agent:collection:create`. The same goes for three MCP v1 scopes that no surface accepted any more:
  `agent:viz:mcp-ui:query`, `agent:viz:mcp-ui:drill-through` and `agent:viz:navigate`. The OAuth server treats them
  as any other scope that is not registered:

  - `POST /oauth/register` now drops a scope that is not registered from `scope`, registers the client with the other
    scopes, and returns the stored `scope` in the response. Before, it returned `invalid_client_metadata` for the
    whole request. A `scope` in which no scope is registered still gets `invalid_client_metadata`.
  - `GET /oauth/authorize` drops them, and returns `invalid_scope` when the request names no other scope.
  - A refresh that names a `scope` drops them, and returns `invalid_scope` when it names no other scope. A refresh
    without `scope` returns the scopes that the refresh token holds, as before.

  The other four stay registered, because Metabot tools use them: `agent:search`, `agent:resource:read`,
  `agent:question:create` and `agent:dashboard:create`. A client whose registration holds one of them can still be
  granted it, and it gives no access. As before, when such a client sends no `resource` parameter and names one of them
  together with MCP scopes, the request is a request for a REST token, so its token holds no MCP scope.

- The git integration settings are renamed from `remote-sync-*` to `git-sync-*`, for example `remote-sync-url` to
  `git-sync-url`; `remote-sync-git-timeout-seconds` becomes `git-sync-timeout-seconds`. `GET /api/setting`,
  `GET /api/session/properties` and the other endpoints that return settings return them under the new names.
  The old names still work as input: in the request bodies of `PUT /api/ee/remote-sync/settings` and
  `POST /api/ee/remote-sync/test-connection`, in `PUT /api/setting`, `GET /api/setting/:key` and
  `PUT /api/setting/:key`, in `config.yml`, and as env vars such as `MB_REMOTE_SYNC_URL`. Where a request or a
  `config.yml` gives both names of a setting, the new name wins. `/api/setting` and `config.yml` now accept the old
  name of every setting renamed with `:deprecated-name`, not only these.

- The in-place search engine is deprecated and will be removed in a future release. `GET /api/search` still accepts
  `search_engine=in-place` and logs a warning; once the engine is removed, it will serve such a request with the default
  engine. `MB_SEARCH_ENGINE=in-place` logs a warning at startup. In a remote sync worktree, `GET /api/search` no longer
  falls back to in-place. Unless in-place is selected, by `search_engine=in-place`, the engine override cookie that
  parameter sets, or `MB_SEARCH_ENGINE=in-place`, it uses the worktree's index, and returns `503 Service Unavailable`
  while that index is still being built.

- Search endpoints ignore `model_ancestors` and no longer add `collection.effective_ancestors` to model results.
  To get a collection's ancestors, use `GET /api/collection/:id`.

- Search endpoints no longer accept `ids` or `display_type`. Requests that include either parameter return
  `400 Bad Request`. To look up known items, use their resource endpoints, such as `GET /api/card/:id`,
  `GET /api/dashboard/:id`, or `GET /api/apps/:slug` from the host page for a Data App.

- `GET /api/search` has a `curated=true` filter, for verified items, items in official or remote-synced collections,
  and Library content. Use `verified=true` for verified items only.

- The `created_at` and `last_edited_at` filters on `GET /api/search` now consistently exclude the given day or minute
  for Before (`~<date>`) and After (`<date>~`).

- `PUT /api/table/:id`, `PUT /api/table`, and `POST /api/data-studio/table/edit` no longer accept `authoritative` for
  `data_authority`, and return `400 Bad Request` for it. A migration changes the existing `authoritative` tables:
  uploaded tables become `ingested`, and other tables become `unconfigured`. Responses no longer contain
  `authoritative`. Uploads are created as `ingested`. Table results from `GET /api/search` no longer contain
  `data_authority`.

- The endpoints that copy warehouse metadata now read and write only format version 2:
  - `POST /api/warehouse/metadata/request` no longer accepts `after`: the request body is only `database_id`. The
    response has `receiver_database_id` and `known`, which describes the metadata that the receiver already has, in
    place of `after`.
  - `POST /api/warehouse/metadata/changes` requires `format_versions`, and returns `400 Bad Request` with the error code
    `metadata-sync-format-version-not-read` when it does not include version 2. The request has
    `receiver_database_id`, which is required, and `known` in place of `after`. The response has
    `receiver_database_id`, and `more` in place of `next`. Each batch of tables, links or stats has `covers`, the
    ranges of tables that it describes in full, and each of its entries has a `hash`.
  - `POST /api/warehouse/metadata/apply` returns `more` and `progress` in place of `next`.

- Endpoints that return a Card, such as `GET /api/card/:id` and `GET /api/card`, no longer return `dimensions` and
  `dimension_mappings`. Before, these endpoints returned a Metric's stored dimension list, or a computed list for a
  Metric created before 0.64. `GET /api/metric/:id` and the other readers of a Metric no longer store the list that
  they compute. Use `GET /api/metric/:id` to get the dimensions of a Metric whether it stores a list or not.

- A Metric now stores the dimension list that a user edited as a list of curated dimensions, each naming its column,
  in place of `dimensions` and `dimension_mappings`, and the upgrade converts each list stored before this release to
  one. Endpoints that return a Card do not return the curated list.
  `GET /api/metric/:id` and `GET /api/metric/:id/dimension` return `dimensions` and `dimension_mappings` in the same
  shape as before, computed from the curated list on each request:

  - A dimension shows the display name of its column unless a user or an import gave it one, and the types, group
    and field values setting that its column has now. Before, these were copies made when the list was stored. A
    list stored before this release keeps the display names it stored until a user renames a dimension or an import
    replaces the list.
  - With `include-orphaned=true`, a dimension whose column is gone or hidden has its `id`, `name`, `status` and
    `status_message`, and the display name, description, default temporal unit and default flag that were set for
    it. Its `effective_type` and `semantic_type` are `null`, it has no `sources` or `group`, and it has no entry in
    `dimension_mappings`. Only admins get orphaned dimensions.
  - `GET /api/metric/:id` and `GET /api/metric/:id/dimension` no longer write to the Metric.

- Endpoints that return a Card, such as `GET /api/card/:id` and `GET /api/card`, no longer return `card_schema`.
  It was the version of the format that Metabase stored the Card in, so nothing replaces it. It was removed without a
  deprecation period: a client that reads it must stop now. A request may still send `card_schema`, for example a
  `PUT /api/card/:id` whose body is a Card in the form that an earlier release returned. Such a request is accepted,
  and the value is ignored.
  Serialization exports no longer hold `card_schema`, and an import ignores it in an export made before this release.

- For a Metric that stores no dimension list, `GET /api/metric/:id` and `GET /api/metric/:id/dimension` return its
  default dimensions, computed by one rule whatever the Metric's age: the columns of the Metric's own table and of the
  joins in its query, with no default dimension. Before, such a Metric created before 0.64 also had a dimension for
  every column reachable through a foreign key, and, as its default dimension, the column of its first breakout that
  maps to a dimension. Those columns can still be added with `POST /api/metric/:id/dimension/add`.

- The `addable` columns of `GET /api/metric/:id/dimension?with-addable=true` leave out the columns the current user
  may not see: those of hidden fields, of tables without unrestricted view-data permission, and those a sandbox
  excludes. Before, `addable` listed them for every user who can read the Metric.

- Responses of `/api/ee/workspace-manager` and `/api/ee/workspace-instance` no longer carry the
  `X-Metabase-Workspaces-Version` header, and `Access-Control-Expose-Headers` no longer lists it. To find out what a
  Metabase supports, read its release in `X-Metabase-Version`, which every API response carries.

- Where remote sync keeps synced content read-only, `POST /api/collection` returns `403 Forbidden` for a new
  collection at the root of the `transforms`, `snippets`, `data-actions` or `data-apps` namespace, and the root of
  these namespaces has `can_write` `false` in every response that includes it, such as `GET /api/collection/root`.
- Actions have a new type, `http_action`, for HTTP actions, which send a request to a third-party service and which
  data apps run. Running and testing them needs the Data Apps premium feature; without it, those endpoints answer
  `402 Payment Required`.
  - Every action that the `/api/action` endpoints return, but for `GET /api/action/public`, has the field
    `http_action`. It is `null` except on an HTTP action, where it holds its definition: the entity id of the service
    it calls as `service`, its `parameters`, its `request` (`method`, the `path` after the service's URL, and maybe
    `headers`, `query`, `body` and `timeout_ms`) and maybe its `response`. The service's URL, headers, timeout,
    identity and response settings apply to the action; a header of the action replaces the service's of the same
    name, ignoring case. Only the service decides whether the user's identity is sent: an action's `request` can't
    have `sign_identity`.
  - Only a remote-sync import writes HTTP actions, which are files in the synced repository. `POST /api/action`,
    `PUT /api/action/:id` and `DELETE /api/action/:id` answer `403` for an HTTP action, for every user, and an HTTP
    action's `can_write` is `false`. An HTTP action's name starts with a letter and holds only letters, digits and
    underscores. Its `collection_id` is a collection of the `data-actions` namespace, or `null` for the root of that
    namespace; a write that puts it anywhere else answers `400`. It can't be public. An HTTP action has no `model_id`,
    `parameters`, `parameter_mappings` or `visualization_settings`; its `parameters` in responses are computed from its
    definition. An `http_action` parameter's `default` must fit its own limits and values.
  - A `data-actions` collection that holds an HTTP action, itself or in a collection below it, is read-only: its
    `can_write` is `false`, as is that of every action in it. Its permissions stay editable.
  - `GET /api/action` leaves HTTP actions out, unless `type` is `http_action`, which needs the Data Apps premium
    feature, or `include-http=true` asks a superuser's list, outside a data app, for them with the other actions.
    Without the Data Apps premium feature, the HTTP actions it lists have no definition. Only superusers read HTTP
    actions, there, with `GET /api/action/:id`, and among the items of `GET /api/collection/:id/items` for a
    `data-actions` collection or its root. A data app never reads them: `GET /api/action/:id` answers `403`.
    `GET /api/action/:id` returns an archived HTTP action, where it answers `404` for an archived action of any other
    type.
  - `GET /api/action` and `GET /api/action/:id` return each HTTP action with `status: {status, reasons}`. `status` is
    `ok`, `needs-setup` when a secret or variable it uses has no value on its service (a variable with a `default`
    counts as set) or it signs the user's identity and JWT SSO isn't set up, or `broken` when its service is missing,
    or its definition was stored unchecked, by an import without the data apps feature, and doesn't pass the checks.
    `reasons` say what is missing or wrong. Next to it, `template_names: {params, secrets, variables}` lists, each
    sorted, the names of the parameters, secrets and variables that its request, merged with its service's, uses, and
    is `null` for a `broken` action.
  - `POST /api/action/:id/execute` runs an HTTP action only for a data app that lists it in its `allowed_actions`,
    called by a user who can open the app and read the action's collection. It answers `403` with the `error-code`
    `not-allowed` to an app that doesn't list it or a request that isn't an app's, `404` with the `error-code`
    `action-missing` for an archived action the app lists, `403` with the `error-code` `no-access` to a user who can't
    read the action's collection, a plain `403` to a user who can't open the app, and `404` for a missing app, a
    disabled one to a non-superuser, or an id that names no action. Success is a `200` whose body holds only the
    result fields the action declares. An error's
    body is `{message, error-code, upstream-status?, errors?}`. The codes are
    `invalid-parameters` (`400`, with `errors` by parameter), `not-configured` and `host-not-allowed` (`400`),
    `upstream-rejected` (`400`), `upstream-unavailable`, `upstream-response-too-large` and
    `upstream-invalid-response` (`502`), `upstream-timeout` (`504`), and `too-many-requests` (`429`, with a
    `Retry-After` of at least 1 second). A `429` answers a user who runs HTTP actions more than 120 times a minute, or
    whose calls that reach the third-party service, the ones not answered from a stored result, pass 60 a minute, each
    counted on each Metabase node on its own. It also answers a call that reached the service when the service
    answered `429`: then it has `upstream-status` and the service's `Retry-After`, at most 300 seconds, or 30 when it
    sent none. For that long, the same Metabase node answers `429`, with the seconds left in `Retry-After`, to every
    call of the action by any user that no stored result answers, a `POST /api/ee/http-action/run` of a definition
    with its entity id included, and doesn't send it. An admin's `POST /api/ee/http-action/test` isn't held back.
    An upstream `503` with `Retry-After` stays `502` `upstream-unavailable`, has the header too, and holds the action
    back the same way. Every answer with `Retry-After` has the same seconds in its body, as the number `retry-after`.
  - `POST /api/action/:id/execute` answers an HTTP action whose service's `response` declares `cache: {ttl_seconds}`
    from the result that a call with the same request stored on the same Metabase node, for up to `ttl_seconds`, or
    the action's own lower `cache: {ttl_seconds}`; an action with `cache: false` keeps no result. Such an action's
    success answers `X-Metabase-Result-Age`, the seconds, rounded up, since the stored result's request was
    sent to the third-party service, `0` when this call sent it or got the result of a call made at the same time,
    and `X-Metabase-Result-TTL`, the `ttl_seconds` it keeps a result for. An action without a cache answers neither
    of them, nor does `POST /api/ee/http-action/run`, which never reads or stores a result. The body takes two more
    keys, which other actions ignore: `fresh: true` skips the stored result and stores a new one when a superuser
    calls, and is ignored for anyone else; `read: true` marks a read hook's call, which is answered `400` with the
    `error-code` `not-cacheable` when the action doesn't cache, before anything runs, as is a `read: true` run of
    such a definition by `POST /api/ee/http-action/run`. Errors are never stored, nor is a result over 1 MiB. A call
    answered from a stored result has `cache_hit` true in its `query_execution` row.
  - `POST /api/action/execute` answers an ad-hoc HTTP action with `400` and the `error-code` `invalid-parameters`, and
    `POST /api/action/:id/public_link` answers an HTTP action with `400`.
  - The new `POST /api/ee/http-action/test` runs an HTTP action for a superuser, with `parameters`: the saved one with
    `action_id` or a draft, `action: {type, http_action}`, and answers `400` to a request with both or neither. A
    draft is checked as a save would check it, but for its name, and its service must exist. It is not saved. The
    answer is a `200` with
    `request: {method, url, headers, body, content_type}`, the request as sent, `response: {status, headers, body,
    content_type, truncated}`, the raw response when one arrived, and either `result`, the declared result fields, or
    `error: {message, error-code}` when the request failed. When a success status failed because a condition of the
    response's `failure_when` matched its body, `error` also has `failure-condition: {index, path}`, the condition's
    index in `failure_when` and its `path`; the execute endpoint's error never names it. A whole `body` of a JSON
    media type (`application/json`, or one ending in `+json`) is its JSON value, with the `content_type`
    `application/json`. Any other `body` is its text, with its media type as `content_type`: `text/plain` for JSON
    that was cut or doesn't parse, and null without one. A request without a body has a null `body` and
    `content_type`. The values of the secrets that the request uses, and of the `X-Metabase-Identity` header, are
    `***` everywhere in it. What stops the request from being built, such as invalid parameters or a secret that isn't
    set, is answered as an error of the endpoint. A data app can't call it: it answers `403`.
  - `POST /api/ee/apps/generate/actions` also takes an HTTP action, `{name, entity_id, type: "http_action",
    http_action}`, the keys of its YAML file, and declares it with `defineHttpAction`: its entity id, and the types
    of the parameters a caller sets, with an enum's values and a list's items, and of its result's fields. It answers
    `400` for a definition the schema of an HTTP action refuses.
  - `GET /api/ee/apps/:slug` answers a superuser with `allowed_actions: [{id, entity_id, name, type, collection_id,
    collection_name}]`, the live actions the app lists. `GET /api/ee/apps/:slug/bundle` answers, on a `200` and a `304`,
    with `X-Metabase-Data-App-Runnable-Actions`, a JSON array of the entity ids of the live actions the app lists that
    the user runs through it, and `Cache-Control: private, no-cache`.
  - The new `POST /api/ee/http-action/:id/cache/invalidate` clears, for superusers only, the result cache of the HTTP
    action with `id`, its id or entity id, on every node, and answers `{cache_invalidated_at}`: a result stored before
    that time isn't served again. An action that doesn't cache has nothing to clear and is answered the same way. Any
    other action, or one that doesn't exist, is a `404`. It works though HTTP actions are read-only. A data app can't
    call it: it answers `403`. Without the data apps feature it answers `402`, for a non-superuser too. The actions
    of `GET /api/action` and `GET /api/action/:id` have `cache_invalidated_at`, `null` except on an HTTP action whose
    cache has been cleared.
  - A dashcard can't hold an HTTP action: `PUT /api/dashboard/:id` answers a dashcard with the `action_id` of one with
    `400`, and a serialization import refuses it.
  - The new `/api/ee/http-service` endpoints read, for superusers only, the services that HTTP actions call: `GET`
    lists them and `GET /:id` reads one. Nobody writes a service through the API: a remote-sync import writes the
    custom ones, and Metabase ships the built-in ones. A service has `name`, `description`, `request` (`url`, and maybe
    `headers`, `timeout_ms` and `sign_identity`), `response`, and the details of its secrets and variables as `secrets`
    and `variables`. Responses add `action_count`, `status` and `status_reasons`. `status` is `needs-setup` while a
    secret or variable that the service or its actions use has no value and no default, or while the service sends the
    user's identity and this instance can't sign it (no JWT SSO, or no JWT SSO secret), and `ok` otherwise.
    `status_reasons` says why, in that order, and is empty for `ok`.
  - The new `/api/ee/http-service/:id/secret` and `/api/ee/http-service/:id/variable` endpoints manage, for
    superusers only, the secrets and variables of a service: `GET` lists them, `GET /:secret-id` (`/:variable-id`)
    reads one, `POST` creates one, `PUT` changes one and `DELETE` deletes one. Each has the `service_entity_id` of
    its service, and its name is unique within it, ignoring case. A secret's `value` is never returned. Its
    `allowed_hosts`, origins such as `https://api.example.com`, are where it may be sent, and a `PUT` that changes
    them needs the `value` again. Each item has `set: true` and `actions`, the `{id, name}` of each unarchived action
    that uses its name. A list ends with `{name, set: false}` for each name that the service lists or uses, or its
    actions use, and no item has. A read-only remote sync doesn't stop these writes. Services, secrets and variables
    are nodes of the dependency graph: the `/api/ee/dependencies` endpoints take and return the entity types
    `http-action-service`, `http-action-secret` and `http-action-variable`, for superusers only. An HTTP action depends
    on its service only, and a service depends on each secret and variable stored under it, used or not.
  - The new `POST /api/ee/http-action/run` runs `action`, an HTTP action as its YAML file holds it but its collection,
    checked as `POST /api/ee/http-action/test` checks a draft, with `parameters`, and saves nothing: a data app's dev
    preview runs the actions it lists before they are on the instance. It answers what
    `POST /api/action/:id/execute` answers for the action once imported: the same status, body and errors. Only a dev
    preview that a superuser's API key authenticates may call it; any other request is answered `403` with the
    `error-code` `not-allowed`. Without the data apps feature it answers `402`.

- `POST /api/action/:id/execute`, `POST /api/action/execute` and
  `POST /api/dashboard/:dashboard-id/dashcard/:dashcard-id/execute` answer a parameter value that is an object, or a
  list that holds a list or an object, with `400`, the `error-code` `invalid-parameters` and `errors` by parameter,
  for every action type, and don't run the action. `POST /api/public/action/:uuid/execute` and
  `POST /api/public/dashboard/:uuid/dashcard/:dashcard-id/execute` answer such a value with `400`. Before, these
  endpoints dropped the value and ran the action without it.

- A `429` from `POST /api/frontend-errors`, `POST /api/analytics-proxy`, `POST /api/metaplow-proxy/send`,
  `POST /oauth/register` or `POST /oauth/authorize/decision` has a `Retry-After` of at least `1`. It answered `0`
  in the last half second of a wait.

- `PUT /api/collection/graph` with the `data-actions` namespace accepts `read` for tenant groups, on a data actions
  collection or on the namespace's root, so that a data app runs the actions there that it lists for tenant users.
  Tenant groups still can't get `write` there, or access to any other collection outside the tenant namespaces.

- `GET /api/ee/dependencies/graph/breaking` without `types` now returns every type of entity that an error can name as
  its cause, such as segments, measures and transforms, not only cards and tables. To keep the old result, pass
  `types` with `card` and `table`. `GET /api/ee/dependencies/counts` without `breaking-types` counts the same way.

- `GET /api/ee/dependencies/graph` and `GET /api/ee/dependencies/graph/dependents` now return saved data tests and
  test fixtures, as nodes of the new types `transform-test`, `card-test`, `segment-test`, `measure-test`,
  `action-test` and `test-fixture`. To leave them out of `/graph/dependents`, pass `dependent-types` without them.

- `POST /api/ee/lint` now reports saved data tests that can no longer run as written, such as a test whose subject
  reads a column that the test's inputs do not declare. Each such test adds a result with the rule `test-refusal`,
  whose severity is `error`, so a report that passed before can now have `status` `failed`.

- A Measure no longer stores its dimension list. `GET /api/measure/:id` computes `dimensions` and `dimension_mappings`
  from the columns of the Measure's query on each request and does not write to the Measure:

  - A dimension shows the display name and the types that its column has now. Before, these were copies made when the
    list was stored.
  - The `id` of a dimension stays the same from one request to the next, but a Measure whose list was stored by an
    earlier release can get other ids than before.
  - `include-orphaned` has no effect, since no dimension of a Measure is orphaned.
  - The dimensions on tables that the user cannot query are left out, even when the user can view the data of those
    tables.

  `GET /api/measure/` no longer returns `dimensions` and `dimension_mappings`, and neither do the Measures of a Table
  returned by other endpoints. Get them from `GET /api/measure/:id`.

- The `/api/ee/apps/generate` endpoints now generate a data app's TypeScript files from the questions and actions of
  its YAML files, with no deprecation period. metabase-cli (`@metabase/cli`) 0.6.1 and earlier send the old requests,
  so they can't generate the files of a data app on Metabase 67. The old requests to the `POST` endpoints return
  `400 Bad Request`.
  - `GET /api/ee/apps/generate/schema`, which returned an app's `src/metabase.schema.ts`, is removed.
  - `POST /api/ee/apps/generate/queries` takes `queries`, the app's questions, each with the `name` to export it
    under, its `entity_id` and its `query`. It returns the text of `src/metabase.queries.ts` as `text/plain`. It no
    longer takes `collection` or `defineQuery` definitions, and no longer returns the questions' YAML files.
  - `POST /api/ee/apps/generate/actions` takes `actions`, the app's implicit actions, each with the `name` to export
    it under, its `entity_id`, its `kind`, its `table_id` and optionally its `visualization_settings`, whose hidden
    fields it leaves out of the parameters and whose defaults make a parameter optional, as a run of the action does.
    It returns the text of `src/metabase.actions.ts` as `text/plain`. It no longer takes `collection` or
    `defineAction` definitions, and no longer returns the actions' YAML files.

## Metabase 0.66.4

- `POST /api/ee/<type>-test`, `PUT /api/ee/<type>-test/:id`, `POST /api/ee/<type>-test/:id/run`,
  `POST /api/revision/revert` and `POST /api/ee/test-suite/:id/run`: card, transform, segment and measure tests are no
  longer refused because of how a database's connections are set up; action tests still are. A card or transform test
  whose tested SQL holds a statement that changes the database is refused with `400` and
  `<type>-test.modifying-statement`. On a database with a connection impersonation policy, a test by a user who is not
  an admin is refused with `403` and `<type>-test.impersonation-statement` when the SQL of an input or an expectation is
  not one `SELECT`. See the 0.67.0 entry.

## Metabase 0.66.2

- `PUT /api/setting/:key`, `PUT /api/setting`, `GET /api/setting`, and `GET /api/setting/:key`: users with Settings
  access who are not admins can no longer read or write the authentication settings listed in the 0.67.0 entry.

- `GET /api/session/properties` no longer returns the MFA settings without a session, or `session-cookie-samesite` to
  non-admins. See the 0.67.0 entry.

- `POST /api/session`: with password login disabled, every password login gets `401 Unauthorized` with
  `errors.password` "did not match, or password login is disabled". See the 0.67.0 entry.

- `GET /api/user/current` no longer returns `permissions.can_access_transforms`. It returns
  `permissions.can_create_transforms` in every edition: `true` when the user is an admin, or a member of the Data
  Analysts group who holds the transforms permission on some database while the `advanced-permissions` feature is
  available.

- These endpoints now return `403 Forbidden` to a user who has the transforms permission but is neither an admin nor a
  member of the Data Analysts group while the `advanced-permissions` feature is available. Before, the transforms
  permission alone was enough. `GET /api/database/:id/syncable_schemas` still accepts users who can manage the
  database, and every user for the attached data warehouse.

  - `GET /api/ee/transforms-python/library/:path`
  - `PUT /api/ee/transforms-python/library/:path`
  - `POST /api/ee/transforms-python/test-run`
  - `GET /api/database/:id/syncable_schemas`

## Metabase 0.66.0

- The save and run endpoints of data tests (`POST /api/ee/<type>-test` and `POST /api/ee/<type>-test/:id/run`, where
  `<type>` is `transform`, `card`, `segment`, `measure` or `action`), and the edit endpoint (`PUT
  /api/ee/<type>-test/:id`) and `POST /api/revision/revert` when they change a test's subject, `inputs`, `expectations`,
  `now` or `parameters`, refuse every test on a database that has no writable connection, or whose writable connection
  sets no detail to a value other than the default connection's, with `422` and the `error-code`
  `<type>-test.shared-write-login`. Before, only a test whose subject modifies tables was refused. Where the database's
  driver lists table privileges, they also refuse a test when the database's default login may insert, update or delete
  on a table, with `422` and `<type>-test.writable-default-login`. When that list cannot be read, they answer `422` and
  `<type>-test.privilege-check-failed`, and a run of a saved test is recorded with the status `error`. They do the same
  when reading the list takes more than 30 seconds. A database with a workspace schema is refused for none of these reasons. They
  also refuse every test on a router or a destination of database routing, with `422` and
  `<type>-test.routing-database`. `POST /api/ee/test-suite/:id/run` reports a member that one of these refuses with the
  status `refused` and an `error` that holds its `error_code`.

- `PUT /api/ee/<type>-test/:id` and `POST /api/revision/revert` return `403` to a user without native query permission
  on the database of the test's subject when they change the test's `now` or `parameters`, as they already did when
  they change its `inputs` or `expectations`.

- The tests that `GET /api/ee/<type>-test` and `GET /api/ee/<type>-test/:id` return, for every type, carry a new key,
  `database_refusal`. Its value is `null`, or the `message`, `error_code` and `database_id` that every run of the test
  gets because of how its subject's database is configured: no writable connection of its own, database routing, a
  driver that does not run data tests, or, for an action test, actions turned off. `can_run` is `false` whenever
  `database_refusal` is not `null`. Neither key accounts for the default login's table privileges, so a run can still
  be refused with `<type>-test.writable-default-login`. Transform tests and action tests also carry `can_run` now, with the
  meaning it has on card, segment and measure tests; on an action test it is also `false` when the action is not a
  query action.

- `POST /api/ee/transform-test`, `POST /api/ee/card-test`, `POST /api/ee/segment-test`, `POST /api/ee/measure-test`
  and `POST /api/ee/action-test` return `400 Bad Request` when another test of the same transform, card, segment,
  measure or action has the same name. The response has the error code `<type>-test.duplicate-name`, for example
  `card-test.duplicate-name`, and a message that names the other test and gives its id. `PUT /api/ee/<type>-test/:id`
  returns the same error when the update changes the test's name or its entity, and another test of the resulting
  entity has the same name. `POST /api/revision/revert` returns it when the reverted test would have the same name as
  another test of its entity. Tests that already share a name are kept, and an update that leaves their name and entity
  unchanged is accepted. A client that gets this error must choose another name, or rename or delete the other test
  first. There is no deprecation period.

- `GET /api/search` with `verified=true` needs the Content verification feature, and returns `402 Payment Required`
  without it. Before, the Official collections feature alone was also accepted.

- `GET /api/search/weights` and `PUT /api/search/weights` no longer have the `library` ranker. Library content gets
  the `official-collection/library` weight of the `official-collection` ranker, in place of `official-collection/official`
  and never with it. `PUT /api/search/weights` returns `400 Bad Request` for `library`, and a stored `library` override
  no longer applies.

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

- `POST /api/ee/transform-test/:id/run` changes its result in four ways. An integer cell outside ±(2^53 − 1) is
  returned as a string. A failing `empty` expectation whose query returns duplicate column names has the `status`
  `error`, with the `error-code` `expectation-failed`, not `failed`. The `truncated` of an `empty` expectation can be
  positive: it is a lower bound on the number of rows left out of `sample`. The `truncated` of an `equals`
  expectation is positive whenever differing rows are left out, and is a lower bound.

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

- `POST /api/ee/remote-sync/create-branch` creates the branch `name` at the tip of the branch that the
  `remote-sync-branch` setting names. It no longer sets `remote-sync-branch` to `name`, and no longer creates the
  branch at the version of the last sync.

- `POST /api/ee/remote-sync/stash` creates the branch `new_branch` at the version of the last sync, not at the tip of
  the branch that `remote-sync-branch` names, and pushes the synced content to it; before the first sync it still
  creates the branch at that tip. It no longer sets `remote-sync-branch` to `new_branch`.

- `POST /api/ee/remote-sync/import`, `POST /api/ee/remote-sync/export` and `GET /api/ee/remote-sync/export-preflight`
  ignore `branch`, and `POST /api/ee/remote-sync/import` ignores `expected_branch`, so none of them returns
  `409 Conflict` when the request names a branch other than `remote-sync-branch`. Each works on the branch of the
  remote sync worktree that the request works in, or else on the branch that `remote-sync-branch` names. An import no
  longer changes `remote-sync-branch`.

- The `400 Bad Request` that `POST /api/ee/remote-sync/import` returns for changes that aren't pushed no longer has
  `dirty_objects`. `GET /api/ee/remote-sync/dirty` lists those changes.

- `PUT /api/ee/remote-sync/settings` ignores `remote-sync-transforms`, and the `remote-sync-transforms` setting has been
  removed.

- `GET /api/ee/remote-sync/has-remote-changes` ignores `force-refresh` and no longer returns `cached`, and the
  `remote-sync-check-changes-cache-ttl-seconds` setting has been removed.

- The items of `GET /api/ee/remote-sync/dirty` are closed maps with `id`, `name`, `model`, `sync_status` and `data`.
  `data` holds the fields of the changed item that the list shows, such as a card's `collection` with its
  `effective_ancestors`, or a segment's `table`. When the item no longer exists, `id` is `0` and `data` is `null`.
  The items no longer have `collection_id`, `created_at`, `updated_at`, `authority_level`, `display`, `query_type`,
  `description`, `table_id`, `table_name` or `card_id` at the top level.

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

- An `entity_id` in a request must be a 21-character NanoID, as Metabase generates them. Requests with any other value,
  such as `POST /api/card` with a made-up `entity_id`, or a `test_entity_id` in a data testing suite, return
  `400 Bad Request`.

## Metabase 0.65.11

- `PUT /api/setting/:key`, `PUT /api/setting`, `GET /api/setting`, and `GET /api/setting/:key`: users with Settings
  access who are not admins can no longer read or write the authentication settings listed in the 0.67.0 entry.

- `GET /api/session/properties` no longer returns the MFA settings without a session, or `session-cookie-samesite` to
  non-admins. See the 0.67.0 entry.

- `POST /api/session`: with password login disabled, every password login gets `401 Unauthorized` with
  `errors.password` "did not match, or password login is disabled". See the 0.67.0 entry.

## Metabase 0.65.0

- `POST /api/transform` and `PUT /api/transform/:id` answer a target table that already exists with
  `409 Conflict` instead of `403 Forbidden`. The message, "A table with that name already exists.", is unchanged.
  `403` remains the answer when the user lacks permission.

## Metabase 0.64.13

- `PUT /api/setting/:key`, `PUT /api/setting`, `GET /api/setting`, and `GET /api/setting/:key`: users with Settings
  access who are not admins can no longer read or write the authentication settings listed in the 0.67.0 entry.

- `GET /api/session/properties` no longer returns the MFA settings without a session, or `session-cookie-samesite` to
  non-admins. See the 0.67.0 entry.

- `POST /api/session`: with password login disabled, every password login gets `401 Unauthorized` with
  `errors.password` "did not match, or password login is disabled". See the 0.67.0 entry.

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

## Metabase 0.58.47

- `PUT /api/setting/:key`, `PUT /api/setting`, `GET /api/setting`, and `GET /api/setting/:key`: users with Settings
  access who are not admins can no longer read or write the authentication settings listed in the 0.67.0 entry,
  except `mfa-enforcement` and `mfa-requirement-deadline`, which 0.58 does not have.

- `GET /api/session/properties` no longer returns `session-cookie-samesite` to non-admins. See the 0.67.0 entry.

- `POST /api/session`: with password login disabled, every password login gets `401 Unauthorized` with
  `errors.password` "did not match, or password login is disabled". See the 0.67.0 entry.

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
