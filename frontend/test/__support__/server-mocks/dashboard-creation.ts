import type { Dashboard } from "metabase-types/api";
import {
  createMockCollection,
  createMockDashboard,
} from "metabase-types/api/mocks";

import { setupRecentViewsAndSelectionsEndpoints } from "./activity";
import {
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
} from "./collection";
import { setupCustomVizPluginListEndpoint } from "./custom-viz-plugin";
import { setupDashboardCreateEndpoint } from "./dashboard";
import { setupLibraryEndpoints } from "./library";

type SetupDashboardCreationEndpointsOpts = {
  dashboard?: Dashboard;
};

export function setupDashboardCreationEndpoints({
  dashboard = createMockDashboard(),
}: SetupDashboardCreationEndpointsOpts = {}) {
  setupCollectionsEndpoints({
    collections: [
      createMockCollection({ id: 1, is_personal: true, can_write: true }),
    ],
    rootCollection: createMockCollection({
      id: "root",
      name: "Our analytics",
      can_write: true,
    }),
  });
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ id: 1, is_personal: true, can_write: true }),
    ],
  });
  setupRecentViewsAndSelectionsEndpoints([]);
  setupCustomVizPluginListEndpoint();
  setupLibraryEndpoints();
  setupDashboardCreateEndpoint(dashboard);
}
