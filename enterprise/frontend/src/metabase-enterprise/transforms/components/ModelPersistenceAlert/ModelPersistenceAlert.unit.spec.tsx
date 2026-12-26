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

const ALERT_TEXT = /You can also use transforms/;
const MODELS_MESSAGE =
  "An admin can convert your models to transforms in Data Studio.";
const MODEL_MESSAGE =
  "An admin can convert this model to a transform in Data Studio.";

describe("ModelPersistenceAlert", () => {
  afterEach(() => {
    reinitialize();
    jest.mocked(trackModelPersistenceAlertLinkClicked).mockClear();
  });

  it("links admins to migrate models page", () => {
    setup();
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
    expect(screen.getByTestId("model-persistence-alert")).toHaveTextContent(
      MODELS_MESSAGE,
    );
    expect(screen.getByRole("link", { name: "Data Studio" })).toHaveAttribute(
      "href",
      "/data-studio/transforms/tools/migrate-models",
    );
  });

  it("links admins to model on migrate models page", () => {
    setup({ modelId: 10 });
    expect(screen.getByTestId("model-persistence-alert")).toHaveTextContent(
      MODEL_MESSAGE,
    );
    expect(screen.getByRole("link", { name: "Data Studio" })).toHaveAttribute(
      "href",
      "/data-studio/transforms/tools/migrate-models?model-id=10",
    );
  });

  it("tracks link click on database page", async () => {
    setup({ triggeredFrom: "database_page" });
    await userEvent.click(screen.getByRole("link", { name: "Data Studio" }));
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledTimes(1);
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledWith({
      modelId: undefined,
      triggeredFrom: "database_page",
    });
  });

  it("tracks link click with model id on model sidebar", async () => {
    setup({ modelId: 10, triggeredFrom: "model_sidebar" });
    await userEvent.click(screen.getByRole("link", { name: "Data Studio" }));
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledTimes(1);
    expect(trackModelPersistenceAlertLinkClicked).toHaveBeenCalledWith({
      modelId: 10,
      triggeredFrom: "model_sidebar",
    });
  });

  it("shows same message without link for non-admins", () => {
    setup({ isAdmin: false });
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
    expect(screen.getByText(MODELS_MESSAGE)).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("shows same model message without link for non-admins", () => {
    setup({ modelId: 10, isAdmin: false });
    expect(screen.getByText(MODEL_MESSAGE)).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("shows message without link in interactive embedding", () => {
    setup({ modelId: 7, isEmbedded: true });
    expect(screen.getByText(MODEL_MESSAGE)).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("has no message without replacement feature", () => {
    setup({ hasReplacementFeature: false });
    expect(screen.getByText(ALERT_TEXT)).toBeInTheDocument();
    expect(screen.queryByText(MODELS_MESSAGE)).not.toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("has no message for non-admins without replacement feature", () => {
    setup({ isAdmin: false, hasReplacementFeature: false });
    expect(screen.queryByText(MODELS_MESSAGE)).not.toBeInTheDocument();
  });
});
