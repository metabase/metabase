import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import { setupModelPersistenceEndpoints } from "__support__/server-mocks/persist";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import Question from "metabase-lib/v1/Question";
import type { ModelCacheState } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
  getMockModelCacheInfo,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { ModelCacheManagementSection } from "./ModelCacheManagementSection";

const ALERT_TEXT = /Model persistence will stop working in a future release/;
const MODEL_ID = 1;

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});

const ordersQuestion = Question.create({
  DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
  DEPRECATED_RAW_MBQL_tableId: ORDERS_ID,
  metadata,
});

interface SetupOpts {
  state?: ModelCacheState;
  hasTransformsFeature?: boolean;
  hasReplacementFeature?: boolean;
}

function setup({
  state = "persisted",
  hasTransformsFeature = true,
  hasReplacementFeature = false,
}: SetupOpts = {}) {
  const model = ordersQuestion.setCard({
    ...ordersQuestion.card(),
    id: MODEL_ID,
    name: "Order model",
    type: "model",
    can_manage_db: true,
  });
  setupModelPersistenceEndpoints([
    getMockModelCacheInfo({
      state,
      card_id: MODEL_ID,
      card_name: "Order model",
    }),
  ]);
  const storeInitialState = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        "transforms-basic": hasTransformsFeature,
        dependencies: hasReplacementFeature,
      }),
    }),
  });
  setupEnterpriseOnlyPlugin("transforms");
  if (hasReplacementFeature) {
    setupEnterpriseOnlyPlugin("replacement");
  }

  renderWithProviders(<ModelCacheManagementSection model={model} />, {
    storeInitialState,
  });
}

describe("ModelCacheManagementSection", () => {
  afterEach(() => {
    reinitialize();
  });

  it.each(["creating", "refreshing", "persisted", "error"] as const)(
    "shows model persistence alert in '%s' state",
    async (state) => {
      setup({ state });
      expect(await screen.findByText(ALERT_TEXT)).toBeInTheDocument();
    },
  );

  it.each(["off", "deletable"] as const)(
    "has no model persistence alert in '%s' state",
    async (state) => {
      setup({ state });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(`path:/api/persist/card/${MODEL_ID}`),
        ).toBe(true),
      );
      expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
    },
  );

  it("has no model persistence alert without transforms feature", async () => {
    setup({ hasTransformsFeature: false });
    expect(
      await screen.findByTestId("model-cache-section"),
    ).toBeInTheDocument();
    expect(screen.queryByText(ALERT_TEXT)).not.toBeInTheDocument();
  });

  it("links admins to model on migrate models page", async () => {
    setup({ hasReplacementFeature: true });
    expect(
      await screen.findByRole("link", {
        name: "An admin can convert this model to a transform in Data Studio.",
      }),
    ).toHaveAttribute(
      "href",
      `/data-studio/transforms/tools/migrate-models?model-id=${MODEL_ID}`,
    );
  });
});
