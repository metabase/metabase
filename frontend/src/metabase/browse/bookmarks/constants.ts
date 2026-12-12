import type { SearchModel } from "metabase-types/api";

export const BOOKMARKED_ITEM_MODELS = [
  "card",
  "dataset",
  "metric",
  "dashboard",
  "collection",
] as const satisfies readonly SearchModel[];
