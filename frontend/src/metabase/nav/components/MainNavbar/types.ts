import type {
  CardId,
  CollectionId,
  DashboardId,
  IconName,
} from "metabase-types/api";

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
  | "official-collections"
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
  hasOfficialCollections: boolean;
  hasExternalCollections: boolean;
  hasDataApps: boolean;
  hasData: boolean;
  hasBookmarks: boolean;
};

export type NavbarTabState = {
  isVisible: boolean;
  isLoading: boolean;
};

export type DataLinks = {
  hasDatabasesLink: boolean;
  hasModelsLink: boolean;
  hasMetricsLink: boolean;
  hasAddDataButton: boolean;
};

export type SelectedEntity = {
  id: CardId | DashboardId;
  collectionId: CollectionId | null | undefined;
  isArchived: boolean;
};
