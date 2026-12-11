import { setupEnterprisePlugins } from "__support__/enterprise";
import { lazyLoaders } from "__support__/lazy-routes";
import {
  setupDatabaseListEndpoint,
  setupListTransformTagsEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderRoutes, screen } from "__support__/ui";
import { Route, toRouteObjects } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { getDataStudioTransformRoutes } from "./routes";

describe("transforms routes", () => {
  it("resolves every page", async () => {
    const loaders = lazyLoaders(getDataStudioTransformRoutes());

    // 17, not 18: the dependencies route is behind a plugin flag that is off here.
    expect(loaders).toHaveLength(17);

    for (const load of loaders) {
      expect((await load()).Component).toBeDefined();
    }
  });

  it("opens the new job page, not a job, at the new job url", async () => {
    setupUserMetabotPermissionsEndpoint();
    setupDatabaseListEndpoint([
      createMockDatabase({ transforms_permissions: "write" }),
    ]);
    setupListTransformTagsEndpoint([]);
    setupEnterprisePlugins();

    renderRoutes(
      toRouteObjects(
        <Route path="data-studio/transforms">
          {getDataStudioTransformRoutes()}
        </Route>,
      ),
      {
        initialRoute: Urls.newTransformJob(),
        storeInitialState: createMockState({
          settings: mockSettings({
            "transforms-enabled": true,
            "token-features": createMockTokenFeatures({
              "transforms-basic": true,
            }),
          }),
          currentUser: createMockUser({ is_superuser: true }),
        }),
      },
    );

    expect(await screen.findByPlaceholderText("Name")).toHaveValue("New job");
    expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
  });
});
