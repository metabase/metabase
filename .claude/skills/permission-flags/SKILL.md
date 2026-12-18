---
name: permission-flags
description: Hard rule shared by the backend and the frontend for what the current user may do. The backend puts a `can_*` key on each entity, computed by the function its endpoint checks, and adds a `can_create_<entities>` key to the current user's permissions only when the frontend cannot compute the create from what the current user already carries (the role and the existing permission flags). The frontend has one `canCreate<X>` selector per entity, combining that key, or else the user's role and existing flags, with the read-only state of the remote sync worktree for an entity that remote sync syncs. A create control reads only its selector; an update control reads the entity's `can_write`; a run control reads its `can_run`. Use when adding or changing an endpoint that acts on an entity, a `can_*` hydration, the permissions of `GET /api/user/current`, a permission selector, or any frontend control or page that triggers an action. Preloaded by every `*-backend-expert` agent.
---

# Permission flags

Whether the current user may do something is decided by the backend. The frontend reads it from flags and selectors,
never from a guess in a component. An entity's flag and its endpoint never disagree: when the flag is false the
endpoint answers 403, and when it is true the endpoint does not, unless the request changes something that needs more
than the flag covers (`mi/can-update?`, below). An update that changes nothing, such as one that sends the stored
description again, may succeed while `can_write` is false. A user's `can_create_<entities>` flag is the exception: it
says whether the user may create some entity of the kind. It leaves out the read-only state of remote sync, which the
frontend's `canCreate<X>` selector adds, and the permissions that a particular request needs, such as those on a
transform's source and target, which `mi/can-create?` checks.

## Backend

- Every action the UI offers on an entity has a key on the entity: `can_read`, `can_write`, `can_run`, and so on. The
  endpoint of the action checks the same hydration: `api/read-check` and `api/write-check` read `:can_read` and
  `:can_write`, and an endpoint with a flag of its own checks `(api/check-403 (:can_run (t2/hydrate row :can_run)))`.
- A key covers every reason to answer 403 for the action on the entity as it is stored: the user's role and
  permissions, a read-only remote sync, a non-default worktree, a disabled feature. Only what a request changes can add a
  reason. A key leaves out the reasons that answer another status, such as the 402 of a reached trial quota.
- `mi/can-create?`, which the create endpoint checks, decides a create. `mi/can-update?` adds to `can_write` what the
  requested change needs beyond it. For example, a transform whose source changes needs query permissions on the new
  source, and one whose target database changes needs the transforms permission on the new target database.
- A `can_create_<entities>` boolean in the `:permissions` of `GET /api/user/current` exists only when the frontend
  cannot compute the create from what `GET /api/user/current` already returns: `is_superuser`, `is_data_analyst` and
  the existing permission flags. Do not add one per entity by default. `can_create_transforms` is such a flag: it needs
  the transforms permission on some database, which no other field of `GET /api/user/current` reports. A user flag
  leaves out the read-only state of remote sync, which the frontend's `canCreate<X>` selector adds.
- A key is a batched hydration and answers a whole list in a fixed number of queries (`backend-model-rules`,
  "Statement counts").
- A test pins the agreement: for each value of the key, it calls the endpoint with a request that changes the entity
  and asserts the status (403 when the key is false, not 403 when it is true).

## Frontend

- One `canCreate<X>` selector per entity, in the feature's `selectors.ts`. It answers whether the user may create the
  entity from the user's `can_create_<entities>` key where one exists, and otherwise from what the current user
  already carries (`getUserIsAdmin`, `getUserIsEntitledAnalyst`, an existing permission flag). For an entity that
  remote sync syncs, it also requires `!getIsCurrentWorktreeReadOnly(state)`.
- A button, menu item, link or page that creates an entity is enabled, disabled or hidden only from its `canCreate<X>`
  selector. A page whose purpose is to create (a "new" page) renders not found when the selector is false.
- A control that changes an existing entity reads the entity's `can_write`; one that runs it reads `can_run`.
- Whether a feature's pages or tab show at all is a selector too, in the same file, from the role and the feature's
  settings. A token feature or plugin decides whether a feature's controls exist (or show an upsell), not whether the
  user may use them.
- No component decides from other data: not `is_superuser`, the remote sync settings, or flags meant for other
  actions. When an action has no key, add a selector to the feature's `selectors.ts` if the user's role and existing
  flags answer it, and otherwise add the key to the backend first. For example, `canUpdateAllTransformJobs` is
  `getUserIsAdmin`, because its endpoint admits only superusers.
- The text of a disabled control's tooltip may come from other data, such as a read-only remote sync or a missing
  database permission. A wrong tooltip text is acceptable; a wrong enabled state is not.
- Specs set the role (`is_superuser`, or `is_data_analyst` with the `advanced_permissions` token feature), the user's
  `can_create_<entities>` key, the remote sync settings (`"git-sync-enabled": true, "git-sync-type": "read-only"`) and
  the entity's `can_*` keys, and cover each control with its selector or key true and false.
