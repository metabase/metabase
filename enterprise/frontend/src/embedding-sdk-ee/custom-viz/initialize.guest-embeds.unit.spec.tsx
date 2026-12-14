import fetchMock from "fetch-mock";
import type { ReactNode } from "react";

import { mockSettings } from "__support__/settings";
import { act, renderWithProviders, screen } from "__support__/ui";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-bundle/lib/provider-props-store";
import { EmbeddingEntityContextProvider } from "metabase/embedding/context";
import { PLUGIN_CUSTOM_VIZ, reinitialize } from "metabase/plugins";
import type { CustomVizDisplayType } from "metabase-types/api";
import {
  createMockCustomVizPluginRuntime,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { initializeSdkCustomVizPlugin } from "./initialize";

const GUEST_LIST_PATH = "/api/ee/custom-viz-plugin/guest/signed-token/list";

interface SetupOpts {
  allowedCustomVisualizations: CustomVizDisplayType[];
  children: ReactNode;
}

function setup({ allowedCustomVisualizations, children }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ "custom-viz": true }),
  });
  initializeSdkCustomVizPlugin();
  ensureMetabaseProviderPropsStore().setProps({ allowedCustomVisualizations });
  fetchMock.get(`path:${GUEST_LIST_PATH}`, [
    createMockCustomVizPluginRuntime({ identifier: "demo-viz", icon: null }),
  ]);
  fetchMock.get("path:/api/ee/custom-viz-plugin/list", []);

  renderWithProviders(
    <EmbeddingEntityContextProvider token="signed-token" uuid={null}>
      {children}
    </EmbeddingEntityContextProvider>,
    { storeInitialState: { settings } },
  );
}

function PluginList() {
  const { plugins, isLoading } = PLUGIN_CUSTOM_VIZ.useCustomVizPlugins();
  const identifiers = plugins?.map(({ identifier }) => identifier).join(", ");
  return <div>{isLoading ? "loading" : `plugins: ${identifiers}`}</div>;
}

function PluginIcon() {
  const getIcon = PLUGIN_CUSTOM_VIZ.useCustomVizPluginsIcon();
  const { isLoading } = getIcon("custom:demo-viz");
  return <div>{isLoading ? "loading" : "icon ready"}</div>;
}

function getRequestedPaths() {
  return fetchMock.callHistory.calls().map(({ url }) => new URL(url).pathname);
}

describe("SDK custom visualization hooks in a guest embed", () => {
  afterEach(() => {
    act(() => ensureMetabaseProviderPropsStore().cleanup());
    reinitialize();
  });

  it("requests the plugins of the token for the plugin list when the allowlist has an entry", async () => {
    setup({
      allowedCustomVisualizations: ["custom:demo-viz"],
      children: <PluginList />,
    });

    expect(await screen.findByText("plugins: demo-viz")).toBeInTheDocument();
    expect(getRequestedPaths()).toEqual([GUEST_LIST_PATH]);
  });

  it("requests nothing for the plugin list when the allowlist is empty", async () => {
    setup({ allowedCustomVisualizations: [], children: <PluginList /> });

    expect(await screen.findByText("plugins:")).toBeInTheDocument();
    expect(getRequestedPaths()).toEqual([]);
  });

  it("requests nothing for the plugin icons when the allowlist is empty", async () => {
    setup({ allowedCustomVisualizations: [], children: <PluginIcon /> });

    expect(await screen.findByText("icon ready")).toBeInTheDocument();
    expect(getRequestedPaths()).toEqual([]);
  });
});
