import _ from "underscore";

import { PLUGIN_LIBRARY } from "metabase/plugins";
import {
  COLLECTION_ITEM_MODELS,
  type CollectionId,
  type CollectionItemModel,
} from "metabase-types/api";

import type { OmniPickerCollectionItem, OmniPickerItem } from "./EntityPicker";

/**
 * Returns true if the item is the collection itself or a descendant of it.
 * Used to prevent circular references when moving or editing collections.
 */
export function isItemInCollectionOrItsDescendants(
  item: Pick<
    OmniPickerCollectionItem,
    "id" | "effective_location" | "location"
  >,
  collectionId: CollectionId | undefined,
): boolean {
  if (collectionId === undefined) {
    return false;
  }

  const location = item.effective_location ?? item.location;
  return (
    item.id === collectionId ||
    location?.split("/").includes(String(collectionId)) === true
  );
}

// A Record, so a new collection item model fails type-check until it says
// whether pickers can list it
const IS_PICKER_COLLECTION_MODEL: Record<CollectionItemModel, boolean> = {
  collection: true,
  dashboard: true,
  document: true,
  card: true,
  dataset: true,
  metric: true,
  "product-analysis": true,
  table: true,
  snippet: true,
  transform: true,
  measure: true,
  action: true,
  "indexed-entity": false,
  exploration: false,
};

export const validCollectionModels = new Set<CollectionItemModel>(
  COLLECTION_ITEM_MODELS.filter((model) => IS_PICKER_COLLECTION_MODEL[model]),
);

export const allCollectionModels = Array.from(validCollectionModels);

const isValidCollectionItemModel = (
  model: OmniPickerItem["model"],
): model is CollectionItemModel =>
  // CollectionItemModel is a closed string union; Set.has needs the narrowed type.
  validCollectionModels.has(model as CollectionItemModel);

export const getValidCollectionItemModels = (
  models: OmniPickerItem["model"][],
): CollectionItemModel[] =>
  _.uniq(models.filter(isValidCollectionItemModel).concat(["collection"]));

/** Shared options for collection item requests across EntityPicker and MiniPicker. */
export const getCollectionItemsOptions = ({
  models,
}: {
  models: OmniPickerItem["model"][];
}) => {
  return {
    models: getValidCollectionItemModels(models),
    // After a downgrade from EE to OSS, isEnabled is false, and we want to show
    // the Library (if it exists) within Our Analytics.
    "include-library": !PLUGIN_LIBRARY.isEnabled,
  };
};
