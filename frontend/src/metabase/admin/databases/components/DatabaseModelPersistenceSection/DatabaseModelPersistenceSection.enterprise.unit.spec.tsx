import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupDatabaseEndpoints,
  setupDatabaseUsageInfoEndpoint,
} from "__support__/server-mocks/database";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import {
  createMockDatabase,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { DatabaseModelPersistenceSection } from "./DatabaseModelPersistenceSection";

const ALERT_TEXT = /Model persistence will stop working in a future release/;

interface SetupOpts {
  hasTransformsFeature?: boolean;
}

function setup({ hasTransformsFeature = true }: SetupOpts = {}) {
  const database = createMockDatabase();
  const state = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transforms-basic": hasTransformsFeature,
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
  });

  it("shows model persistence alert with transforms feature", () => {
    setup();
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
  });

  it("has no model persistence alert without transforms feature", () => {
    setup({ hasTransformsFeature: false });
    expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
  });
});
