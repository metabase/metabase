import { getObjectEntries } from "metabase/utils/objects";
import type { EnabledSearchModel } from "metabase-types/api";

export const SearchFilterKeys = {
  Type: "type",
  Verified: "verified",
  CreatedBy: "created_by",
  CreatedAt: "created_at",
  LastEditedBy: "last_edited_by",
  LastEditedAt: "last_edited_at",
  NativeQuery: "search_native_query",
  SearchTrashedItems: "archived",
  PersonalCollections: "filter_items_in_personal_collection",
} as const;

// A Record, so adding a search model fails type-check until it says whether
// search offers it as a type
const IS_ENABLED_SEARCH_TYPE: Record<EnabledSearchModel, boolean> = {
  dashboard: true,
  card: true,
  dataset: true,
  metric: true,
  "product-analysis": true,
  collection: true,
  database: true,
  table: true,
  action: true,
  "indexed-entity": true,
  document: true,
  exploration: true,
  "data-app": true,
  measure: false,
  transform: false,
};

export const enabledSearchTypes: EnabledSearchModel[] = getObjectEntries(
  IS_ENABLED_SEARCH_TYPE,
)
  .filter(([, isEnabled]) => isEnabled)
  .map(([model]) => model);

export const SearchContextTypes = {
  SEARCH_BAR: "search-bar",
  SEARCH_APP: "search-app",
} as const;
