---
name: permission-flags
description: Hard rule shared by the backend and the frontend. The backend computes every permission the UI acts on as a flag, a `can_*` key of the entity or a `can_create_<entities>` key of the current user's permissions, with the function its endpoint checks. The frontend enables, disables and hides buttons, menu items, links and pages only from those flags. Use when adding or changing an endpoint that acts on an entity, a `can_*` hydration, the permissions of `GET /api/user/current`, or any frontend control or page that triggers an action. Preloaded by every `*-backend-expert` agent.
---

# Permission flags

Whether the current user may do something is decided once, by the backend. The response says it as a flag, and the
frontend reads the flag without guessing. A flag and its endpoint never disagree: when the flag is true the endpoint
accepts the request, and when it is false the endpoint answers 403.

## Backend

- Every action the UI offers on an entity has a key on the entity: `can_read`, `can_write`, `can_run`, `can_cancel`,
  and so on. The endpoint of the action checks the same hydration: `api/read-check` and `api/write-check` read
  `:can_read` and `:can_write`, and an endpoint with a flag of its own checks
  `(api/check-403 (:can_run (t2/hydrate row :can_run)))`.
- Every entity the UI can create has a `can_create_<entities>` boolean in the `:permissions` of
  `GET /api/user/current` (`can_create_transforms`, `can_create_transform_jobs`, `can_create_transform_tags`). It is
  computed by the function that the create endpoint checks, and it is always present.
- A flag covers every reason for a refusal: the user's permissions, a read-only remote sync, a non-default worktree, a
  disabled feature. The frontend needs no other data to decide.
- A flag is a batched hydration and answers a whole list in a fixed number of queries (`backend-model-rules`,
  "Statement counts").
- A test pins the agreement: for each value of the flag, it calls the endpoint and asserts the status (403 when the
  flag is false, not 403 when it is true).

## Frontend

- A button, menu item, link, form control or page that triggers an action is enabled, disabled or hidden only from
  the backend flag for that action: the entity's `can_*` key (or another key the backend computes on it for that
  action, such as a Database's `transforms_permissions`) or the current user's `can_create_*` key. A selector over
  `getUser(state).permissions` reads the latter, defaulting to `false`.
- No decision from other data: not `is_superuser`, the remote sync settings, or a combination of flags meant for other
  actions. Two exceptions:
  - an endpoint that only superusers may call by its own check, which the frontend may gate on `is_superuser`;
  - a token feature or plugin, which decides whether a feature's controls exist at all (or show an upsell), not
    whether the user may use them.
- A page whose purpose is one action (a "new" page) renders not found when its flag is false.
- When an action has no flag, add the flag to the backend first.
- The text of a disabled control's tooltip may come from other data, such as a read-only remote sync or a missing
  database permission. A wrong tooltip text is acceptable; a wrong enabled state is not.
- Specs set the flags in their mocks (`createMockUserPermissions({ can_create_transform_jobs: true })`, the entity's
  `can_write`) and cover the control with the flag true and false.
