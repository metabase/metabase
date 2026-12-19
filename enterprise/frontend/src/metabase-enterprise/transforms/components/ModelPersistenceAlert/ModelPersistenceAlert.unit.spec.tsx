import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { CardId } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ModelPersistenceAlert } from "./ModelPersistenceAlert";

type SetupOpts = {
  modelId?: CardId;
  hasReplacementFeature?: boolean;
  isAdmin?: boolean;
};

function setup({
  modelId,
  hasReplacementFeature = true,
  isAdmin = true,
}: SetupOpts = {}) {
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        dependencies: hasReplacementFeature,
      }),
    }),
  });
  setupEnterprisePlugins();

  renderWithProviders(<ModelPersistenceAlert modelId={modelId} />, {
    storeInitialState: state,
  });
}

describe("ModelPersistenceAlert", () => {
  afterEach(() => {
    reinitialize();
  });

  it("links to the migrate models page", () => {
    setup();
    expect(
      screen.getByText(/Model persistence is being replaced by transforms/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Convert models to transforms" }),
    ).toHaveAttribute("href", "/data-studio/transforms/tools/migrate-models");
  });

  it("links to the model on the migrate models page", () => {
    setup({ modelId: 10 });
    expect(
      screen.getByRole("link", { name: "Convert this model to a transform" }),
    ).toHaveAttribute(
      "href",
      "/data-studio/transforms/tools/migrate-models?model-id=10",
    );
  });

  it("has no link without the replacement feature", () => {
    setup({ hasReplacementFeature: false });
    expect(
      screen.getByText(/Model persistence is being replaced by transforms/),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("has no link for non-admins", () => {
    setup({ isAdmin: false });
    expect(
      screen.getByText(/Model persistence is being replaced by transforms/),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
