import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { reinitialize } from "metabase/plugins";
import {
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ModelPersistenceConfiguration } from "./ModelPersistenceConfiguration";

const ALERT_TEXT = /Model persistence will stop working in a future release/;
const MODELS_MESSAGE =
  "An admin can convert your models to transforms in Data Studio.";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

interface SetupOpts {
  persistedModelsEnabled?: boolean;
  hasTransformsFeature?: boolean;
  hasReplacementFeature?: boolean;
}

function setup({
  persistedModelsEnabled = true,
  hasTransformsFeature = true,
  hasReplacementFeature = false,
}: SetupOpts = {}) {
  const settings = createMockSettings({
    "persisted-models-enabled": persistedModelsEnabled,
    "token-features": createMockTokenFeatures({
      "transforms-basic": hasTransformsFeature,
      dependencies: hasReplacementFeature,
    }),
  });
  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints([]);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings(settings),
  });
  setupEnterpriseOnlyPlugin("transforms");
  if (hasReplacementFeature) {
    setupEnterpriseOnlyPlugin("replacement");
  }

  renderWithProviders(<ModelPersistenceConfiguration />, {
    storeInitialState: state,
  });
}

describe("ModelPersistenceConfiguration", () => {
  afterEach(() => {
    reinitialize();
    jest.mocked(trackSimpleEvent).mockClear();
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

  it("tracks link click from performance page", async () => {
    setup({ hasReplacementFeature: true });
    await userEvent.click(screen.getByRole("link", { name: MODELS_MESSAGE }));
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "model_persistence_alert_link_clicked",
      target_id: null,
      triggered_from: "performance_page",
    });
  });
});
