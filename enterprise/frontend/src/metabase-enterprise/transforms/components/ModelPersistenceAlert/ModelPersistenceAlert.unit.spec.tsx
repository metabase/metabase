import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import type { ModelPersistenceAlertTriggeredFrom } from "metabase/plugins";
import type * as IframeUtils from "metabase/utils/iframe";
import { isWithinIframe } from "metabase/utils/iframe";
import { trackModelPersistenceAlertLinkClicked } from "metabase-enterprise/transforms/analytics";
import type { CardId } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ModelPersistenceAlert } from "./ModelPersistenceAlert";

jest.mock("metabase-enterprise/transforms/analytics");

jest.mock("metabase/utils/iframe", () => ({
  ...jest.requireActual<typeof IframeUtils>("metabase/utils/iframe"),
  isWithinIframe: jest.fn(() => false),
}));

type SetupOpts = {
  modelId?: CardId;
  triggeredFrom?: ModelPersistenceAlertTriggeredFrom;
  hasReplacementFeature?: boolean;
  isAdmin?: boolean;
  isEmbedded?: boolean;
};

function setup({
  modelId,
  triggeredFrom = "database_page",
  hasReplacementFeature = true,
  isAdmin = true,
  isEmbedded = false,
}: SetupOpts = {}) {
  jest.mocked(isWithinIframe).mockReturnValue(isEmbedded);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: isAdmin }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        dependencies: hasReplacementFeature,
      }),
    }),
  });
  setupEnterprisePlugins();

  renderWithProviders(
    <ModelPersistenceAlert modelId={modelId} triggeredFrom={triggeredFrom} />,
    {
      storeInitialState: state,
    },
  );
}

describe("ModelPersistenceAlert", () => {
  afterEach(() => {
    reinitialize();
    jest.mocked(trackModelPersistenceAlertLinkClicked).mockClear();
  });

  it("links to the migrate models page", () => {
    setup();
    expect(
      screen.getByText(
        /Model persistence will stop working in a future release/,
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Convert your models to transforms" }),
    ).toHaveAttribute("href", "/data-studio/transforms/tools/migrate-models");
    expect(screen.queryByText(/An admin can convert/)).not.toBeInTheDocument();
  });

  it("links to the model on the migrate models page", () => {
    setup({ modelId: 10 });
    expect(
      screen.getByRole("link", { name: "Convert this model to a transform" }),
    ).toHaveAttribute(
      "href",
      "/data-studio/transforms/tools/migrate-models?model-id=10",
    );
    expect(screen.queryByText(/An admin can convert/)).not.toBeInTheDocument();
  });

  it("tracks link click on database page", async () => {
    setup({ triggeredFrom: "database_page" });
    await userEvent.click(
      screen.getByRole("link", { name: "Convert your models to transforms" }),
    );
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledTimes(1);
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledWith({
      modelId: undefined,
      triggeredFrom: "database_page",
    });
  });

  it("tracks link click with model id on model sidebar", async () => {
    setup({ modelId: 10, triggeredFrom: "model_sidebar" });
    await userEvent.click(
      screen.getByRole("link", { name: "Convert this model to a transform" }),
    );
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledTimes(1);
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledWith({
      modelId: 10,
      triggeredFrom: "model_sidebar",
    });
  });

  it("has no link without the replacement feature", () => {
    setup({ hasReplacementFeature: false });
    expect(
      screen.getByText(
        /Model persistence will stop working in a future release/,
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("tells non-admins that an admin can convert models", () => {
    setup({ isAdmin: false });
    expect(
      screen.getByText(
        "An admin can convert your models to transforms in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("tells non-admins that an admin can convert this model", () => {
    setup({ modelId: 10, isAdmin: false });
    expect(
      screen.getByText(
        "An admin can convert this model to a transform in Data Studio.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("has no admin message for non-admins without the replacement feature", () => {
    setup({ isAdmin: false, hasReplacementFeature: false });
    expect(screen.queryByText(/An admin can convert/)).not.toBeInTheDocument();
  });

  it("has no admin message for non-admins in interactive embedding", () => {
    setup({ isAdmin: false, isEmbedded: true });
    expect(screen.queryByText(/An admin can convert/)).not.toBeInTheDocument();
  });

  it("has no link in interactive embedding", () => {
    setup({ modelId: 7, isEmbedded: true });
    expect(
      screen.getByText(
        /Model persistence will stop working in a future release/,
      ),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.queryByText(/An admin can convert/)).not.toBeInTheDocument();
  });
});
