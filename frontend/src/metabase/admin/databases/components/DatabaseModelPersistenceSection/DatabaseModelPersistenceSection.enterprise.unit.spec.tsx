import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDatabaseEndpoints,
  setupDatabaseUsageInfoEndpoint,
} from "__support__/server-mocks/database";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { reinitialize } from "metabase/plugins";
import {
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { DatabaseModelPersistenceSection } from "./DatabaseModelPersistenceSection";

const ALERT_TEXT = /Model persistence will stop working in a future release/;
const MODELS_MESSAGE =
  "An admin can convert your models to transforms in Data Studio.";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

interface SetupOpts {
  hasTransformsFeature?: boolean;
  hasReplacementFeature?: boolean;
}

function setup({
  hasTransformsFeature = true,
  hasReplacementFeature = false,
}: SetupOpts = {}) {
  const database = createMockDatabase();
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transforms-basic": hasTransformsFeature,
        dependencies: hasReplacementFeature,
      }),
    }),
    entities: createMockEntitiesState({ databases: [database] }),
  });
  setupDatabaseEndpoints(database);
  setupDatabaseUsageInfoEndpoint(database, {
    question: 0,
    dataset: 0,
    metric: 0,
    segment: 0,
    transform: 0,
  });
  setupEnterpriseOnlyPlugin("transforms");
  if (hasReplacementFeature) {
    setupEnterpriseOnlyPlugin("replacement");
  }

  renderWithProviders(
    <DatabaseModelPersistenceSection
      database={database}
      isModelPersistenceEnabled
    />,
    { storeInitialState: state },
  );
}

describe("DatabaseModelPersistenceSection", () => {
  afterEach(() => {
    reinitialize();
    jest.mocked(trackSimpleEvent).mockClear();
  });

  it("shows model persistence alert with transforms feature", () => {
    setup();
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
  });

  it("has no model persistence alert without transforms feature", () => {
    setup({ hasTransformsFeature: false });
    expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
  });

  it("tracks link click from database page", async () => {
    setup({ hasReplacementFeature: true });
    await userEvent.click(screen.getByRole("link", { name: MODELS_MESSAGE }));
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "model_persistence_alert_link_clicked",
      target_id: null,
      triggered_from: "database_page",
    });
  });
});
