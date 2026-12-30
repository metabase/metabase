import fetchMock from "fetch-mock";

import { mockSettings } from "__support__/settings";
import { act, renderWithProviders, waitFor } from "__support__/ui";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-bundle/lib/provider-props-store";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { EmbeddingEntityContextProvider } from "metabase/embedding/context";
import { PLUGIN_CUSTOM_VIZ, reinitialize } from "metabase/plugins";
import { visualizations } from "metabase/viz-core";
import { createPluginSandbox } from "metabase-enterprise/custom_viz/sandbox";
import {
  createMockCustomVizPluginRuntime,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { initializeSdkCustomVizPlugin } from "./initialize";

jest.mock("metabase-enterprise/custom_viz/sandbox", () => ({
  createPluginSandbox: jest.fn(),
}));

const IDENTIFIER = "demo-viz";
const DISPLAY = `custom:${IDENTIFIER}`;
const GUEST_PATH = "/api/ee/custom-viz-plugin/guest/signed-token";
const BUNDLE_PATH = `${GUEST_PATH}/7/bundle`;

let renderedLoading: boolean | undefined;

function Embed() {
  const { loading } = PLUGIN_CUSTOM_VIZ.useAutoLoadCustomVizPlugin(DISPLAY);
  renderedLoading = loading;
  return null;
}

function setup() {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ "custom-viz": true }),
  });
  initializeSdkCustomVizPlugin();
  ensureMetabaseProviderPropsStore().setProps({
    allowedCustomVisualizations: [],
  });
  fetchMock.get(`path:${GUEST_PATH}/list`, [
    createMockCustomVizPluginRuntime({
      id: 7,
      identifier: IDENTIFIER,
      icon: null,
      bundle_url: BUNDLE_PATH,
      bundle_hash: "hash",
    }),
  ]);
  fetchMock.get(`path:${BUNDLE_PATH}`, "bundle source");

  renderWithProviders(
    <EmbeddingEntityContextProvider token="signed-token" uuid={null}>
      <Embed />
    </EmbeddingEntityContextProvider>,
    { storeInitialState: { settings } },
  );
}

function getRequestedPaths() {
  return fetchMock.callHistory.calls().map(({ url }) => new URL(url).pathname);
}

describe("SDK custom visualization hooks in a guest embed", () => {
  beforeEach(() => {
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;
    renderedLoading = undefined;
    jest.mocked(createPluginSandbox).mockResolvedValue({
      evaluate: () => () => ({ mount: () => undefined }),
    });
  });

  afterEach(() => {
    act(() => ensureMetabaseProviderPropsStore().cleanup());
    reinitialize();
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
  });

  it("never downloads or registers a custom visualization that the page doesn't allow", async () => {
    setup();

    await waitFor(() => expect(renderedLoading).toBe(false));
    const result = await PLUGIN_CUSTOM_VIZ.loadCustomVizPluginForDisplay(
      jest.fn(),
      DISPLAY,
      "signed-token",
    );

    expect(result).toEqual({ status: "unavailable" });
    expect(visualizations.has(DISPLAY)).toBe(false);
    expect(getRequestedPaths()).toEqual([]);

    // Control: without this, an embed that never loads anything would pass too
    act(() =>
      ensureMetabaseProviderPropsStore().setProps({
        allowedCustomVisualizations: [DISPLAY],
      }),
    );
    await waitFor(() => expect(getRequestedPaths()).toContain(BUNDLE_PATH));
  });
});
