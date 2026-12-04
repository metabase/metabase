import { getEntityTypes } from "metabase/redux/embedding-data-picker";
import type { State, StoreDashboard } from "metabase/redux/store";
import type { CollectionId, DashboardId } from "metabase-types/api";

const getCurrentDashboard = (state: State): StoreDashboard | undefined => {
  const { dashboardId, dashboards } = state.dashboard;
  return dashboardId !== null ? dashboards[dashboardId] : undefined;
};

export const getCurrentDashboardId = (state: State): DashboardId | undefined =>
  getCurrentDashboard(state)?.id;

export const getCurrentDashboardCollectionId = (
  state: State,
): CollectionId | null | undefined => getCurrentDashboard(state)?.collection_id;

export const getIsCurrentDashboardArchived = (state: State): boolean =>
  getCurrentDashboard(state)?.archived ?? false;

export const getHasTableEntityType = (state: State): boolean =>
  getEntityTypes(state).includes("table");

export const getHasModelEntityType = (state: State): boolean =>
  getEntityTypes(state).includes("model");
