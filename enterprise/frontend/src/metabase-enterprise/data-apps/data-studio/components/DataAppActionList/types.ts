import type {
  BaseEntityId,
  CollectionItem,
  HttpAction,
} from "metabase-types/api";

type DataAppActionRowBase = {
  id: string;
  name: string;
  /** `null` for an id that names no action. */
  typeLabel: string | null;
};

/**
 * A row of a data app's Actions tab: an action in the app's collection, which the app may run without listing it, an
 * HTTP action on its allowed list, or an id on that list that names no live HTTP action.
 */
export type DataAppActionRow = DataAppActionRowBase &
  (
    | { kind: "collection-action"; item: CollectionItem }
    | { kind: "http-action"; entityId: BaseEntityId; action: HttpAction }
    | { kind: "missing-action"; entityId: BaseEntityId }
  );
