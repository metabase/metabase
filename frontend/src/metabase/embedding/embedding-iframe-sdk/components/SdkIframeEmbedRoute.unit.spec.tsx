import fetchMock from "fetch-mock";
import { UnsecuredJWT } from "jose";

import { setupSdkPlugins } from "__support__/enterprise";
import {
  setupCurrentUserEndpoint,
  setupEmbedPreviewQuestionEndpoints,
  setupPropertiesEndpoints,
} from "__support__/server-mocks";
import { act, mockGetBoundingClientRect, render, screen } from "__support__/ui";
import type * as EmbeddingConfig from "metabase/embedding/config";
import { getCollectorHostUrl, initMetaplow } from "metabase/utils/metaplow";
import { visualizations } from "metabase/viz-core";
import type { CustomVizDisplayType } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockCustomVizPluginRuntime,
  createMockEmbedDataset,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { listenForEajsMessages } from "../utils/post-message";

import { SdkIframeEmbedRoute } from "./SdkIframeEmbedRoute";

jest.mock("metabase/utils/metaplow", () => ({
  getCollectorHostUrl: jest.fn(() => "https://collector.example.com/api"),
  initMetaplow: jest.fn(),
  trackMetaplowEvent: jest.fn(),
  trackMetaplowPageView: jest.fn(),
}));

jest.mock("../utils/post-message");

jest.mock("metabase/embedding/config", () => ({
  ...jest.requireActual<typeof EmbeddingConfig>("metabase/embedding/config"),
  isEmbedPreview: () => true,
}));

jest.mock("metabase-enterprise/settings", () => ({
  hasPremiumFeature: (feature: string) => feature === "custom-viz",
}));

// The plugin bundle runs inside a near-membrane sandbox that jsdom cannot host.
jest.mock("metabase-enterprise/custom_viz/sandbox", () => ({
  createPluginSandbox: async () => ({
    evaluate: () => () => ({
      VisualizationComponent: () => null,
      mount: (_component: unknown, container: Element) => {
        container.textContent = "Custom visualization rendered";
        return { update: () => undefined, unmount: () => undefined };
      },
    }),
  }),
}));

describe("SdkIframeEmbedRoute analytics", () => {
  it("initializes Metabase Track for the iframe leg, posting to the collector directly", async () => {
    await import("./SdkIframeEmbedRoute");

    expect(getCollectorHostUrl).toHaveBeenCalled();
    expect(initMetaplow).toHaveBeenCalledWith(
      expect.objectContaining({
        hostUrl: "https://collector.example.com/api",
        getUserId: expect.any(Function),
      }),
    );
  });
});

interface SetupOpts {
  questionId: number;
}

const setup = ({ questionId }: SetupOpts) => {
  const identifier = `viz-${questionId}`;
  const display: CustomVizDisplayType = `custom:${identifier}`;
  const token = new UnsecuredJWT({
    resource: { question: questionId },
    params: {},
  }).encode();
  const pluginsPath = `/api/preview_embed/custom-viz-plugin/${token}`;
  const plugin = createMockCustomVizPluginRuntime({
    id: questionId,
    identifier,
    bundle_url: `${pluginsPath}/${questionId}/bundle`,
    icon: null,
  });

  setupCurrentUserEndpoint(createMockUser());
  setupPropertiesEndpoints(
    createMockSettings({
      "enable-embedding-modular": true,
      "token-features": createMockTokenFeatures({ "custom-viz": true }),
    }),
  );
  setupEmbedPreviewQuestionEndpoints(
    token,
    createMockCard({ id: questionId, display }),
    createMockEmbedDataset({
      data: {
        cols: [
          createMockColumn({ name: "One" }),
          createMockColumn({ name: "Two" }),
        ],
        rows: [["Alpha", "Beta"]],
      },
    }),
  );
  fetchMock.get(`path:${pluginsPath}/list`, [plugin]);
  fetchMock.get(`path:${plugin.bundle_url}`, "bundle");

  jest.mocked(listenForEajsMessages).mockReturnValue(jest.fn());
  setupSdkPlugins();
  render(<SdkIframeEmbedRoute />);

  const options = jest.mocked(listenForEajsMessages).mock.lastCall?.[0];
  if (options?.messageSource !== "embed.js") {
    throw new Error("Expected a listener for host messages");
  }

  const sendAllowlist = (allowedCustomVisualizations: CustomVizDisplayType[]) =>
    act(async () =>
      options.handler(
        {
          type: "metabase.embed.setSettings",
          data: {
            componentName: "metabase-question",
            instanceUrl: "http://localhost",
            isGuest: true,
            token,
            allowedCustomVisualizations,
          },
        },
        new MessageEvent("message", { origin: "http://localhost" }),
      ),
    );

  return { display, sendAllowlist };
};

describe("SdkIframeEmbedRoute custom visualizations in the guest preview", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  afterEach(() => {
    for (const display of [...visualizations.keys()]) {
      if (display.startsWith("custom:")) {
        visualizations.delete(display);
      }
    }
  });

  it("draws a question with its custom visualization when the allowlist comes after the default visualization is drawn", async () => {
    const { display, sendAllowlist } = setup({ questionId: 2 });

    await sendAllowlist(["custom:previous-question"]);
    expect(await screen.findByTestId("table-root")).toBeInTheDocument();

    await sendAllowlist([display]);

    expect(
      await screen.findByText("Custom visualization rendered"),
    ).toBeInTheDocument();
  });
});
