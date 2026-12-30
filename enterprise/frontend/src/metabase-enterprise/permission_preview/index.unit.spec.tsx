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

function setup({
  hasAdvancedPermissions,
}: {
  hasAdvancedPermissions: boolean;
}) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({
      advanced_permissions: hasAdvancedPermissions,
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

  // First in the file: `reinitialize` would wipe a tab registered by importing the plugin.
  it("guard: adds no tab where the plugin isn't initialized, as in the open source edition", () => {
    renderWithProviders(<PermissionsTabs tab="data" onChangeTab={jest.fn()} />);

    expect(getTabNames()).toEqual(["Data", "Collections"]);
    expect(PLUGIN_APPLICATION_PERMISSIONS.getRoutes()).toBeNull();
  });

  it("adds no tab without advanced permissions", () => {
    const storeInitialState = setup({ hasAdvancedPermissions: false });

    renderWithProviders(
      <PermissionsTabs tab="data" onChangeTab={jest.fn()} />,
      {
        storeInitialState,
      },
    );

    expect(getTabNames()).toEqual(["Data", "Collections", "Application"]);
  });

  describe("inside an iframe, e.g. full app embed", () => {
    beforeEach(() => {
      window.overrideIsWithinIframe = true;
    });

    afterEach(() => {
      window.overrideIsWithinIframe = false;
    });

    it("adds no tab, because the embedding page can't frame the preview", () => {
      const storeInitialState = setup({ hasAdvancedPermissions: true });

      renderWithProviders(
        <PermissionsTabs tab="data" onChangeTab={jest.fn()} />,
        { storeInitialState },
      );

      expect(getTabNames()).toEqual(["Data", "Collections", "Application"]);
    });
  });
});
