import { createSelector } from "@reduxjs/toolkit";

import type { State, StoreDashboard } from "metabase/redux/store";

const getDashboardId = (state: State) => state.dashboard.dashboardId;

const getDashboards = (state: State) => state.dashboard.dashboards;

export const getCurrentDashboard = createSelector(
  [getDashboardId, getDashboards],
  (dashboardId, dashboards): StoreDashboard | undefined =>
    dashboardId !== null ? dashboards[dashboardId] : undefined,
);
