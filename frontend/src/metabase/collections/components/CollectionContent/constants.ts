import {
  COLLECTION_ITEM_MODELS,
  type CollectionItemModel,
} from "metabase-types/api";

export type {
  CollectionContentTableColumn,
  CollectionContentTableColumnsMap,
} from "metabase/common/collections/columns";
export { DEFAULT_VISIBLE_COLUMNS_LIST } from "metabase/common/collections/columns";

export const COLLECTION_PAGE_SIZE = 25;

// Search and type filters appear once a collection has more items than this.
export const FILTERS_VISIBILITY_THRESHOLD = 10;

// A Record, so a new collection item model fails type-check until it says
// whether the collection page lists it
const IS_COLLECTION_PAGE_MODEL: Record<CollectionItemModel, boolean> = {
  dashboard: true,
  dataset: true,
  card: true,
  metric: true,
  "product-analysis": true,
  snippet: true,
  collection: true,
  document: true,
  table: true,
  exploration: true,
  "indexed-entity": false,
  transform: false,
  measure: false,
  action: false,
};

export const ALL_MODELS: CollectionItemModel[] = COLLECTION_ITEM_MODELS.filter(
  (model) => IS_COLLECTION_PAGE_MODEL[model],
);

export const TYPE_FILTER_MODELS = [
  "collection",
  "dashboard",
  "dataset",
  "card",
  "metric",
  "product-analysis",
  "document",
  "exploration",
  "table",
] as const satisfies readonly CollectionItemModel[];

export type CollectionTypeFilterModel = (typeof TYPE_FILTER_MODELS)[number];
