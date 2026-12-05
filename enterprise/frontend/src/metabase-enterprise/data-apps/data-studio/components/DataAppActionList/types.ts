import type { BaseEntityId, HttpActionStatus } from "metabase-types/api";

/**
 * A row of a data app's Actions tab: an action in the app's collection, which the app may run without listing it, an
 * HTTP action on its allowed list, or an id on that list that names no live HTTP action.
 */
export type DataAppActionRow = {
  id: string;
  name: string;
  /** `null` for an id that names no action. */
  typeLabel: string | null;
  /** The page the row opens, none for an id that names no action. */
  url?: string;
  status?: HttpActionStatus;
  /** The id on the allowed list, which the row's menu removes; none for an action in the collection. */
  entityId?: BaseEntityId;
};
