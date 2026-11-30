import {
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderRoutes, renderWithProviders, screen } from "__support__/ui";
import { PermissionsTabs } from "metabase/admin/permissions/components/PermissionsPageLayout/PermissionsTabs";
import { PLUGIN_APPLICATION_PERMISSIONS, reinitialize } from "metabase/plugins";
import { Route, toRouteObjects } from "metabase/router";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { initializePlugin } from "./index";

interface SetupOpts {
  hasFeature: boolean;
}

function setupPlugin({ hasFeature }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({
      advanced_permissions: hasFeature,
    }),
  });
  PLUGIN_APPLICATION_PERMISSIONS.tabs = [
    { name: "Application", value: "application" },
  ];
  initializePlugin();

  return createMockState({
    settings,
    currentUser: createMockUser({ is_superuser: true }),
  });
}

function getTabNames() {
  return screen.getAllByRole("tab").map((tab) => tab.textContent);
}

describe("permission preview plugin", () => {
  afterEach(() => {
    reinitialize();
  });

  it("adds Preview access as the last permissions tab with advanced permissions", () => {
    const storeInitialState = setupPlugin({ hasFeature: true });

    renderWithProviders(
      <PermissionsTabs tab="data" onChangeTab={jest.fn()} />,
      {
        storeInitialState,
      },
    );

    expect(getTabNames()).toEqual([
      "Data",
      "Collections",
      "Application",
      "Preview access",
    ]);
  });

  it("adds no tab without advanced permissions", () => {
    const storeInitialState = setupPlugin({ hasFeature: false });

    renderWithProviders(
      <PermissionsTabs tab="data" onChangeTab={jest.fn()} />,
      {
        storeInitialState,
      },
    );

    expect(getTabNames()).toEqual(["Data", "Collections", "Application"]);
  });

  it("adds no tab where the plugin isn't initialized, as in the open source edition", () => {
    renderWithProviders(<PermissionsTabs tab="data" onChangeTab={jest.fn()} />);

    expect(getTabNames()).toEqual(["Data", "Collections"]);
    expect(PLUGIN_APPLICATION_PERMISSIONS.getRoutes()).toBeNull();
  });

  it("shows the picker with nobody picked at an old link under preview-access", async () => {
    const storeInitialState = setupPlugin({ hasFeature: true });
    setupUsersEndpoints([]);
    setupTenantEntpoints([]);

    renderRoutes(
      toRouteObjects(
        <Route path="/admin/permissions">
          {PLUGIN_APPLICATION_PERMISSIONS.getRoutes()}
        </Route>,
      ),
      {
        initialRoute: "/admin/permissions/preview-access/tenant/5",
        storeInitialState,
      },
    );

    expect(
      await screen.findByText(
        "Select a user or group to see what they can open",
      ),
    ).toBeInTheDocument();
  });
});
