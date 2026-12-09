import type { CollectionId } from "metabase-types/api";

import type { SelectedItem } from "../types";

export type CollectionTreeSelection = {
  selectedId: SelectedItem["id"];
  ancestorIds: CollectionId[];
};

export type CollectionTreeExpansion = {
  expandedIds: ReadonlySet<CollectionId>;
  onToggleExpand: (id: CollectionId) => void;
};
