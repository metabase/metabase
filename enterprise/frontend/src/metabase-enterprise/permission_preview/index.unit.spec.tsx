import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { PermissionsTabs } from "metabase/admin/permissions/components/PermissionsPageLayout/PermissionsTabs";
import { PLUGIN_APPLICATION_PERMISSIONS, reinitialize } from "metabase/plugins";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { initializePlugin } from "./index";

function setupWithoutFeature() {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ advanced_permissions: false }),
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

  // First in the file: `reinitialize` would wipe a tab registered by importing the plugin.
  it("guard: adds no tab where the plugin isn't initialized, as in the open source edition", () => {
    renderWithProviders(<PermissionsTabs tab="data" onChangeTab={jest.fn()} />);

    expect(getTabNames()).toEqual(["Data", "Collections"]);
    expect(PLUGIN_APPLICATION_PERMISSIONS.getRoutes()).toBeNull();
  });

  it("adds no tab without advanced permissions", () => {
    const storeInitialState = setupWithoutFeature();

    renderWithProviders(
      <PermissionsTabs tab="data" onChangeTab={jest.fn()} />,
      {
        storeInitialState,
      },
    );

    expect(getTabNames()).toEqual(["Data", "Collections", "Application"]);
  });
});
