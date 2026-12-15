import type {
  CardId,
  CollectionId,
  CollectionItem,
  DashboardId,
} from "metabase-types/api";

export type NavbarCollection = {
  id: CollectionId;
  name: CollectionItem["name"];
  type?: CollectionItem["type"];
  authority_level?: CollectionItem["authority_level"];
  personal_owner_id?: CollectionItem["personal_owner_id"];
  is_remote_synced?: CollectionItem["is_remote_synced"];
  is_library_root?: CollectionItem["is_library_root"];
  is_sample?: CollectionItem["is_sample"];
  can_write?: CollectionItem["can_write"];
  here?: CollectionItem["here"];
  below?: CollectionItem["below"];
  children?: NavbarCollection[];
  non_navigable?: boolean;
};

export type SelectedItem = {
  type: "card" | "collection" | "dashboard" | "non-entity";
  id?: number | string;
  url?: string;
};

export type NavbarSelection = {
  card?: SelectedItem;
  dashboard?: SelectedItem;
  collection?: SelectedItem;
  nonEntity?: SelectedItem;
};

export type CollectionTreeSelection = {
  selectedId: SelectedItem["id"];
  ancestorIds: CollectionId[];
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
