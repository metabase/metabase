import type { HttpActionTypes } from "./types";

/**
 * Declares an HTTP action that a data app lists: the entity id of the saved
 * action, and the types of the parameters a caller sets and of its result,
 * which type the hooks. `mb data-app generate-actions` generates these
 * declarations from the files of the actions the app lists in its
 * `allowed_actions`. A production build runs the saved action, and an admin's
 * dev preview runs it from its file in the app's repository.
 */
export function defineHttpAction<const TDefinition extends HttpActionTypes>(
  definition: TDefinition,
): TDefinition & { readonly type: "http_action" } {
  return { ...definition, type: "http_action" };
}
