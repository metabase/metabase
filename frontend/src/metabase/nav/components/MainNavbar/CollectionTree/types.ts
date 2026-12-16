import type { CollectionId } from "metabase-types/api";

export type CollectionTreeExpansion = {
  expandedIds: ReadonlySet<CollectionId>;
  onToggleExpand: (id: CollectionId) => void;
};
