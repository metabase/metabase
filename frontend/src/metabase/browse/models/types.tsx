export type { ModelResult, RecentModel } from "metabase-types/api";

export type SortColumn = "name" | "collection" | "description";

export type ModelFilterSettings = {
  verified?: boolean;
};
