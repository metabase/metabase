import type { CardId, CollectionId, DashboardId } from "metabase-types/api";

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
