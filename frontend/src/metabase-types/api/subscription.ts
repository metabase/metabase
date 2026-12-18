import type { DashCardId, DashboardCard, DashboardId } from "./dashboard";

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
