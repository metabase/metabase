import type { ReactNode } from "react";

import type {
  Collection,
  CollectionItem,
  CollectionItemModel,
  IconName,
  Table,
} from "metabase-types/api";

export type LibrarySectionType = "data" | "metrics";

export type EmptyStateData = {
  model: "empty-state";
  sectionType: LibrarySectionType;
  description: string;
  actionLabel: string;
  actionUrl?: string;
};

export type CollectionItemData = Pick<CollectionItem, "model" | "name"> &
  Partial<
    Pick<
      CollectionItem,
      | "id"
      | "description"
      | "collection_id"
      | "archived"
      | "collection_position"
      | "last-edit-info"
      | "namespace"
      | "can_write"
      | "here"
      | "below"
    >
  >;

export type CollectionData = Collection & {
  model: "collection";
};

export type TableData = Table & {
  model: "table";
};

export type TreeItemModel = CollectionItemModel | "empty-state";

export type TreeItem = {
  id: string;
  name: string;
  icon: IconName;
  updatedAt?: string;
  model: TreeItemModel;
  parentCollectionName?: string;
  data: CollectionItemData | CollectionData | TableData | EmptyStateData;
  children?: TreeItem[];
  childrenLoaded?: boolean;
  /** After the name. */
  badge?: ReactNode;
  /** A row the user can see but neither open nor select, such as an HTTP action without the Data apps feature. */
  isLocked?: boolean;
};
