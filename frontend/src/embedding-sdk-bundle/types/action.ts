import type { SdkEntityId } from "embedding-sdk-bundle/types/entity";

/** How the raw SDK names an action: the id it was given. */
export type SdkActionId = number | SdkEntityId;

/**
 * How a data app names an action: a `defineAction` definition of an implicit
 * action. The dev preview runs it from its file in the app's repository,
 * without saving it, and a production build runs the action `entityId` names.
 */
export type SdkActionDefinition = {
  entityId: SdkEntityId;
  kind: "row/create" | "row/update" | "row/delete";
  /**
   * The table the dev preview of an app built against an older SDK runs the
   * action on.
   *
   * @deprecated A data app passes a `defineAction` definition without `table`.
   */
  table?: { id: number };
};

/**
 * How a data app names an HTTP action: its `defineHttpAction` declaration. A
 * production build runs the saved action `entityId` names, and an admin's dev
 * preview runs it from its file in the app's repository.
 */
export type SdkHttpActionDefinition = {
  type: "http_action";
  entityId: SdkEntityId;
};

/**
 * How a data app built against an older SDK names an action: the saved action
 * `action.id` names, by its entity ID or numeric id.
 *
 * @deprecated A data app passes a `defineAction` definition with `entityId`.
 */
export type SdkLegacyActionDefinition = {
  action: { id: SdkActionId };
};

export type SdkActionInput =
  | SdkActionId
  | SdkActionDefinition
  | SdkHttpActionDefinition
  | SdkLegacyActionDefinition;
