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

- Sandbox writes (`POST /api/mt/gtap`, `PUT /api/mt/gtap/:id`, and each entry of `sandboxes` in
  `PUT /api/permissions/graph`) no longer accept a non-`null` `card_id`, returning `400 Bad Request` with `error-code`
  `card-id-replaced` (`card_id: null` is ignored). Writes take `query` instead (an MBQL 5, legacy MBQL, or native query
  map) and an optional `source_question_id`:
  - **Omitting `query` vs. `null`:** on creation, omitting `query` or sending `query: null` creates an attribute-only
    sandbox. On update, omitting `query` leaves the sandbox's query and sandbox questions unchanged; sending
    `query: null` makes the sandbox attribute-only and deletes its sandbox questions.
  - **How a sandbox stores its query:** when `query` is provided, Metabase inlines its snippets, segments, and measures
    and saves it as the sandbox's own top sandbox question (creating it on first query and updating it in place on later
    writes, keeping `card_id` stable). The sandbox owns its top question and every copy `query` reaches at any depth;
    previously owned copies no longer reached are deleted. `source_question_id`, when sent with `query`, records the
    saved question it was copied from and gives the top question that card's `type` (`question`, `model`, or `metric`;
    defaults to `question` when omitted on creation or `null`, and is preserved when omitted on update).
  - **Using saved questions:** a sandbox `query` cannot reference ordinary saved questions directly. To base a sandbox
    on a saved question `Q` or reference saved questions inside `query`, first call `POST /api/mt/gtap/copy` with their
    IDs, then send the copied `query` (with `source_question_id: Q`) or reference the returned copy IDs from `copy_ids`.
  - **Validation:** writes return `400 Bad Request` (with `message` and, where applicable, `error-code`) and change
    nothing when `card_id` is non-`null` (`card-id-replaced`); when `query` references a missing question
    (`missing-question`), an ordinary question or another sandbox's copy (`foreign-reference`), the sandbox's own top
    question (`circular-reference`), two copies of the same original (`duplicate-snapshot`), or an unowned copy also
    referenced by another sandbox in the same `PUT /api/permissions/graph` write (`foreign-reference`); when snippets,
    segments, or measures cannot be inlined (`missing-snippet`, `circular-snippet`, `malformed-template`,
    `snippet-changes-template`, `undefined-card-tag`, `snippet-limit`, `invalid-segment-or-measure`); when `query` is on
    a different database than the sandbox's table (`other-database`); when `query` is not `null` in a
    remote sync worktree (`no-sandbox-questions`); when the table's database does not support
    `saved-question-sandboxing` (`saved-question-sandboxing-unsupported`); when `query` returns columns whose types do
    not match the table (`expected`, `actual`); or when `attribute_remappings` targets a column that an MBQL `query`
    does not return (`missing-remapping-column`).
  - **Responses:** `GET /api/mt/gtap`, `GET /api/mt/gtap/:id`, `POST /api/mt/gtap`, `PUT /api/mt/gtap/:id`, and each
    element of `sandboxes` in the `PUT /api/permissions/graph` response now include `questions` (`[]` when
    attribute-only; otherwise the sandbox's own top question first, followed by each copy it reaches in depth-first
    order, once each). Each item has `id`, `name`, `type`, `source_question_id`, `copied_at`, `query`, and
    `question_ids` (sorted IDs of copies it references directly). `card_id` is still returned and holds the ID of the
    sandbox's top question (or `null`). `GET /api/permissions/graph` does not return `sandboxes`.
  - **Direct edits to sandbox questions:** `PUT /api/card/:id` returns `400 Bad Request` if it attempts to change a
    sandbox question's `dataset_query`, `result_metadata`, or `type`, and `POST /api/revision/revert` returns
    `400 Bad Request` for any sandbox question.

- `POST /api/mt/gtap/validate` now accepts a single sandbox write in the shape of an entry of `sandboxes` in
  `PUT /api/permissions/graph`: either `id` (an existing sandbox; `table_id` and `group_id` are not required, and an
  unknown `id` returns `404 Not Found`) or both `group_id` and `table_id` (a new sandbox), along with optional
  `attribute_remappings`, `query`, `source_question_id`, `card_id` (non-`null` refused with `400`), and `permission_id`
  (ignored). It runs all pre-write save checks, including the database's `saved-question-sandboxing` feature when
  `query` is non-`null`, without writing anything, and returns `204 No Content` or the save's `400 Bad Request`
  (`message` and any `error-code`). Neither `validate` nor a save checks the column types of a newly edited native
  query, whose columns are known only after it runs.

- New `POST /api/mt/gtap/copy` (superuser, Sandboxes feature; returns `200 OK`) creates unowned sandbox questions
  (copies, also called snapshots) from saved questions, models, or metrics, transitively copying every question they
  reference at any depth with snippets, segments, and measures inlined so each copy references only copies.
  - **Request:** `card_ids` (required, non-empty list of card IDs to copy) and optional `snapshot_ids` (IDs of the
    copies that the sandbox's draft query already uses).
  - **Reuse:** if `snapshot_ids` includes or reaches (at any depth) a copy of an original question, that original is not
    copied again and the existing copy is reused. If it reaches multiple copies of the same original, the copy with the
    highest `id` is chosen. Reused copies appear in `copy_ids` (for originals in `card_ids` or referenced by a new copy)
    and are omitted from `questions`.
  - **Response:** `questions` (newly created copies in the same object shape as sandbox `questions`, with new copies for
    `card_ids` first) and `copy_ids` (map of original card ID to copy card ID, new or reused, for each card in
    `card_ids` and each card referenced by a new copy).
  - Returns `400 Bad Request` with an `error-code` and creates no copies if any question cannot be copied
    (`missing-question`, `circular-reference`, inlining errors, or `no-sandbox-questions` in a remote sync worktree).

- New `POST /api/mt/gtap/reread` (superuser, Sandboxes feature; returns `200 OK`) copies the original questions of some
  of a sandbox draft's copies again, and replaces those copies in the draft query. Nothing that a sandbox uses changes
  until a sandbox write saves the returned `query`.
  - **Request:** `query` (required; the sandbox's draft query) and `snapshot_ids` (required, non-empty list of IDs of the
    copies to replace, each reachable from `query` at any depth).
  - **Reuse:** other copies reachable from `query` are reused as by `POST /api/mt/gtap/copy`, except for the copies that
    those in `snapshot_ids` reference at any depth, which are not reused.
  - **Response:**
    - `questions`: newly created copies, in the same object shape as sandbox `questions`.
    - `query`: the draft query updated with `replacements`, and with direct references to copied originals replaced by
      their copies.
    - `replacements`: map of replaced copy ID to replacement copy ID for copies reachable from the draft `query` that
      were superseded by a fresh copy or by a higher-ID copy of the same original. Any copy referencing a replaced copy
      is replaced by a new copy appended to `questions`.
    - `added`: IDs of copies reachable from the returned `query` whose original had no copy reachable from the draft
      `query`.
    - `dropped`: IDs of copies reachable from the draft `query` whose original no longer has a copy reachable from the
      returned `query`.
  - Returns `400 Bad Request` with an `error-code` and creates no copies if an ID in `snapshot_ids` is not a copy
    reachable from `query` (`not-a-snapshot`), if its original was deleted or archived (`source-question-deleted`,
    `source-question-archived`), or if a question cannot be copied (the codes of `POST /api/mt/gtap/copy`).

- New `POST /api/mt/gtap/translate` (superuser, Sandboxes feature; returns `200 OK`, writes nothing) translates card
  references in a sandbox draft `query` between the draft's copies (`snapshot_ids`) and the original saved questions
  they were copied from.
  - **Request:** `query` (query map), `snapshot_ids` (list of copy card IDs held by the draft), and `to` (`"originals"`
    or `"snapshots"`).
  - **`to: "originals"`:** replaces each copy in `snapshot_ids` whose original question still exists (including archived
    originals) with that original's ID; copies whose original was deleted keep their own ID, and other card IDs are left
    unchanged. Returns `{"query": ..., "cards": [...]}` where each element of `cards` (`id`, `name`, `type`, `display`,
    `database_id`, `table_id`, `dataset_query`, `result_metadata`) presents the replaced copy's frozen query and columns
    under its original question's `id` and `name`.
  - **`to: "snapshots"`:** replaces each original question ID that has a copy in `snapshot_ids` (even if the original
    was deleted) with that copy's ID, leaving other ordinary question IDs untouched. Returns `{"query": ...}` (no
    `cards` key), or `400 Bad Request` (`error-code` `foreign-reference`) if the resulting query directly references any
    sandbox question not in `snapshot_ids` (another sandbox's copy, an unheld copy, or a sandbox's own top question).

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

- `POST /api/search/re-init` returns `409 Conflict`, with `error-code` `search-index-busy` and the busy `engine`, while
  another rebuild of that engine's index is running. Retry after it finishes. The app-DB index is reset first, so a
  `409` for `semantic` comes after the app-DB index was reset.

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

- `POST /api/upload/csv` now creates a saved question over the uploaded table instead of a model, and returns that
  question's id. Clients that pass the returned id to endpoints that accept only models, such as
  `POST /api/model-index`, must first turn the question into a model with `PUT /api/card/:id` and `"type": "model"`.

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
