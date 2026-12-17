import type { RegularCollectionId } from "./collection";
import type { DashCardId, DashboardCard, DashboardId } from "./dashboard";
import type { BaseEntityId } from "./entity-id";
import type { Channel } from "./notification-channels";
import type { Parameter } from "./parameters";
import type { User } from "./user";

export interface DashboardSubscription {
  archived: boolean;
  can_write: boolean;
  cards: SubscriptionSupportingCard[];
  channels: Channel[];
  collection_id: RegularCollectionId | null;
  collection_position: number | null;
  created_at: string;
  creator: User;
  creator_id: number;
  dashboard_id: DashboardId;
  disable_links: boolean;
  entity_id: BaseEntityId;
  id: number;
  name: string | null;
  parameters: Parameter[];
  skip_if_empty: boolean;
  updated_at: string;
}

/** The subscription while it is being edited: server-generated fields are still optional. */
export type DraftDashboardSubscription = Pick<
  DashboardSubscription,
  "cards" | "channels"
> &
  Partial<
    Pick<
      DashboardSubscription,
      | "id"
      | "name"
      | "dashboard_id"
      | "parameters"
      | "skip_if_empty"
      | "archived"
      | "can_write"
      | "collection_id"
      | "collection_position"
      | "created_at"
      | "creator"
      | "creator_id"
      | "disable_links"
      | "entity_id"
      | "updated_at"
    >
  >;

export type DashboardSubscriptionData =
  | DashboardSubscription
  | DraftDashboardSubscription;

export type SubscriptionSupportingCard = Pick<
  DashboardCard["card"],
  "id" | "collection_id" | "description" | "display" | "name" | "download_perms"
> & {
  include_csv: boolean;
  include_xls: boolean;
  dashboard_card_id: DashCardId;
  dashboard_id: DashboardId;
  parameter_mappings: DashboardCard["parameter_mappings"];
  format_rows?: boolean;
  pivot_results?: boolean;
};
