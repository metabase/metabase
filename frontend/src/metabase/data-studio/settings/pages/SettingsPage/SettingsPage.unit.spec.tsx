import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  findRequests,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import type { SettingDefinition } from "metabase-types/api";
import {
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { SettingsPage } from "./SettingsPage";

const TRANSFORMS_ENABLED_PATH = "path:/api/setting/transforms-enabled";

interface SetupOpts {
  isAdmin?: boolean;
  transformsEnabled?: boolean;
  transformsSetupComplete?: boolean;
  hasTransformTableRemapping?: boolean;
  isRemappingEnabled?: boolean;
  settingDefinitions?: SettingDefinition[];
}

const setup = ({
  isAdmin = true,
  transformsEnabled = false,
  transformsSetupComplete = true,
  hasTransformTableRemapping = false,
  isRemappingEnabled = false,
  settingDefinitions = [],
}: SetupOpts = {}) => {
  const settingsValues = createMockSettings({
    "transforms-enabled": transformsEnabled,
    "transforms-setup-complete": transformsSetupComplete,
    "transform-table-remapping-enabled": isRemappingEnabled,
    "token-features": createMockTokenFeatures({
      "transform-table-remapping": hasTransformTableRemapping,
    }),
  });

  setupSettingsEndpoints(settingDefinitions);
  setupPropertiesEndpoints(settingsValues);

  renderWithProviders(
    <Route
      path="/"
      element={
        <div>
          <SettingsPage />
          <UndoListing />
        </div>
      }
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: mockSettings(settingsValues),
      }),
      withRouter: true,
    },
  );
};

describe("SettingsPage", () => {
  beforeEach(() => {
    fetchMock.removeRoutes();
    fetchMock.clearHistory();
  });

  it("should show an empty state when there are no settings to configure", () => {
    setup({ isAdmin: false });

    expect(screen.getByText("Nothing to configure yet")).toBeInTheDocument();
    expect(
      screen.getByText(
        "There aren't any settings for you to change right now.",
      ),
    ).toBeInTheDocument();
  });

  it("should show an empty state when transforms setup is incomplete", () => {
    setup({ transformsSetupComplete: false });

    expect(screen.getByText("Nothing to configure yet")).toBeInTheDocument();
  });

  it("should render the transforms setting for admins after setup is complete", () => {
    setup();

    expect(screen.getByText("Settings")).toBeInTheDocument();
    expect(screen.getByText("Transforms")).toBeInTheDocument();
    expect(
      screen.getByText(/When enabled, data analysts and admins can write/),
    ).toBeInTheDocument();
    expect(screen.getByRole("switch")).not.toBeChecked();
  });

  it("should optimistically update the switch and persist on success", async () => {
    setup();
    setupUpdateSettingEndpoint({ status: 204 });

    const toggle = screen.getByRole("switch");
    expect(toggle).not.toBeChecked();

    await userEvent.click(toggle);

    expect(toggle).toBeChecked();

    await waitFor(async () => {
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].url).toContain("/api/setting/transforms-enabled");
      expect(puts[0].body).toEqual({ value: true });
    });

    expect(toggle).toBeChecked();
  });

  it("should revert the switch and show a toast when the backend update fails", async () => {
    setup({ transformsEnabled: true });
    fetchMock.put(TRANSFORMS_ENABLED_PATH, 400);

    const toggle = screen.getByRole("switch");
    expect(toggle).toBeChecked();

    await userEvent.click(toggle);

    await waitFor(async () => {
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].body).toEqual({ value: false });
    });

    expect(toggle).toBeChecked();
    expect(
      await screen.findByText("Failed to update setting"),
    ).toBeInTheDocument();
  });

  it("should turn on table remapping", async () => {
    setup({ hasTransformTableRemapping: true });
    setupUpdateSettingEndpoint();

    const toggle = screen.getByRole("switch", {
      name: "Transform table remapping",
    });
    expect(toggle).not.toBeChecked();
    await userEvent.click(toggle);

    await waitFor(async () => {
      expect(await findRequests("PUT")).toEqual([
        expect.objectContaining({
          url: expect.stringContaining(
            "/api/setting/transform-table-remapping-enabled",
          ),
          body: { value: true },
        }),
      ]);
    });
    expect(toggle).toBeChecked();
  });

  it("should turn off table remapping, also before transforms are set up", async () => {
    setup({
      hasTransformTableRemapping: true,
      isRemappingEnabled: true,
      transformsSetupComplete: false,
    });
    setupUpdateSettingEndpoint();

    const toggle = screen.getByRole("switch", {
      name: "Transform table remapping",
    });
    expect(toggle).toBeChecked();
    await userEvent.click(toggle);

    await waitFor(async () => {
      expect(await findRequests("PUT")).toEqual([
        expect.objectContaining({ body: { value: false } }),
      ]);
    });
    expect(toggle).not.toBeChecked();
  });

  it("should not let a setting from an environment variable be changed", async () => {
    setup({
      hasTransformTableRemapping: true,
      isRemappingEnabled: true,
      settingDefinitions: [
        createMockSettingDefinition({
          key: "transform-table-remapping-enabled",
          value: true,
          is_env_setting: true,
          env_name: "MB_TRANSFORM_TABLE_REMAPPING_ENABLED",
        }),
      ],
    });

    expect(
      await screen.findByText("MB_TRANSFORM_TABLE_REMAPPING_ENABLED"),
    ).toBeInTheDocument();
    const toggle = screen.getByRole("switch", {
      name: "Transform table remapping",
    });
    expect(toggle).toBeChecked();
    expect(toggle).toBeDisabled();
    expect(screen.getByRole("switch", { name: "Transforms" })).toBeEnabled();
  });

  it("should not show the table remapping setting without the feature", () => {
    setup();
    expect(
      screen.queryByText("Transform table remapping"),
    ).not.toBeInTheDocument();
  });

  it("should not show the table remapping setting to people who are not admins", () => {
    setup({ isAdmin: false, hasTransformTableRemapping: true });
    expect(
      screen.queryByText("Transform table remapping"),
    ).not.toBeInTheDocument();
  });
});
