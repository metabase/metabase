import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import {
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { ModelPersistenceConfiguration } from "./ModelPersistenceConfiguration";

const ALERT_TEXT = /Model persistence will stop working in a future release/;

interface SetupOpts {
  persistedModelsEnabled?: boolean;
  hasTransformsFeature?: boolean;
}

function setup({
  persistedModelsEnabled = true,
  hasTransformsFeature = true,
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "persisted-models-enabled": persistedModelsEnabled,
    "token-features": createMockTokenFeatures({
      "transforms-basic": hasTransformsFeature,
    }),
  });
  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints([]);
  const state = createMockState({ settings: mockSettings(settings) });
  setupEnterpriseOnlyPlugin("transforms");

  renderWithProviders(<ModelPersistenceConfiguration />, {
    storeInitialState: state,
  });
}

describe("ModelPersistenceConfiguration", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows model persistence alert when persistence is on", () => {
    setup();
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
  });

  it("has no model persistence alert when persistence is off", () => {
    setup({ persistedModelsEnabled: false });
    expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
  });

  it("has no model persistence alert without transforms feature", () => {
    setup({ hasTransformsFeature: false });
    expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
  });
});
