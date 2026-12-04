import type { CollectionTreeItem } from "metabase/common/collections/utils";
import type { IconName } from "metabase-types/api";

export type SelectedItem = {
  type: "card" | "collection" | "dashboard" | "non-entity";
  id?: number | string;
  url?: string;
};

export type SelectedItems = {
  card?: SelectedItem;
  collection?: SelectedItem;
  dashboard?: SelectedItem;
  nonEntity?: SelectedItem;
};

export type NavbarTabId =
  | "getting-started"
  | "collections"
  | "external-collections"
  | "data-apps"
  | "data"
  | "bookmarks";

export type NavbarTab = {
  id: NavbarTabId;
  label: string;
  icon: IconName;
};

export type NavbarTabVisibility = {
  hasGettingStarted: boolean;
  hasExternalCollections: boolean;
  hasDataApps: boolean;
  hasData: boolean;
  hasBookmarks: boolean;
};

export type NavbarCollections = {
  collections: CollectionTreeItem[];
  examplesCollection: CollectionTreeItem | undefined;
  libraryTree: CollectionTreeItem[];
};

export type DataLinks = {
  hasDatabasesLink: boolean;
  hasModelsLink: boolean;
  hasMetricsLink: boolean;
  hasAddDataButton: boolean;
};
