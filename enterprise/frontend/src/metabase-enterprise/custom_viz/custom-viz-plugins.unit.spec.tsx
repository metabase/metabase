import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { renderWithProviders, waitFor } from "__support__/ui";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { EmbeddingEntityContextProvider } from "metabase/embedding/context";
import { defer } from "metabase/utils/promise";
import { visualizations } from "metabase/viz-core";
import type { CustomVizDisplayType } from "metabase-types/api";
import { createMockCustomVizPluginRuntime } from "metabase-types/api/mocks";
import { isCustomVizDisplay } from "metabase-types/guards/visualization";

import {
  unregisterCustomVizDisplay,
  useAutoLoadCustomVizPlugin,
} from "./custom-viz-plugins";
import { createPluginSandbox } from "./sandbox";

jest.mock("./sandbox", () => ({ createPluginSandbox: jest.fn() }));

// Loaded and failed plugins are remembered for the life of the page, so each
// test has a plugin of its own.
let pluginCount = 0;
const displaysOfTest: CustomVizDisplayType[] = [];

function setupPlugin() {
  pluginCount += 1;
  const id = 1000 + pluginCount;
  const identifier = `guest-viz-${pluginCount}`;
  const display: CustomVizDisplayType = `custom:${identifier}`;
  displaysOfTest.push(display);
  const guestPath = (token: string) =>
    `/api/ee/custom-viz-plugin/guest/${token}`;
  return {
    id,
    display,
    listRoute: (token: string) => `path:${guestPath(token)}/list`,
    bundleUrl: (token: string) => `${guestPath(token)}/${id}/bundle`,
    bundleRoute: (token: string) => `path:${guestPath(token)}/${id}/bundle`,
    plugin: (token: string, bundleHash = "first-hash") =>
      createMockCustomVizPluginRuntime({
        id,
        identifier,
        icon: null,
        bundle_url: `${guestPath(token)}/${id}/bundle`,
        bundle_hash: bundleHash,
      }),
  };
}

// What each embed drew in its latest render. React can leave the render that
// follows a finished load uncommitted until the next update in this test
// environment, so the checks read the render, not the page.
const rendered = new Map<string, { loading: boolean; custom: boolean }>();

function LoadingState({ name, display }: { name: string; display: string }) {
  const { loading } = useAutoLoadCustomVizPlugin(display);
  rendered.set(name, {
    loading,
    custom: isCustomVizDisplay(display) && visualizations.has(display),
  });
  return null;
}

function Embed({
  name,
  token,
  display,
}: {
  name: string;
  token: string | null;
  display: string;
}) {
  return (
    <EmbeddingEntityContextProvider token={token} uuid={null}>
      <LoadingState name={name} display={display} />
    </EmbeddingEntityContextProvider>
  );
}

async function waitForReady(name: string) {
  await waitFor(() => {
    expect(rendered.get(name)?.loading).toBe(false);
  });
}

async function waitForRequest(route: string) {
  await waitFor(() => {
    expect(fetchMock.callHistory.calls(route)).toHaveLength(1);
  });
}

function drawsCustomViz(name: string) {
  return rendered.get(name)?.custom;
}

describe("useAutoLoadCustomVizPlugin in guest embeds", () => {
  beforeEach(() => {
    setupEnterprisePlugins();
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;
    rendered.clear();
    jest.mocked(createPluginSandbox).mockResolvedValue({
      evaluate: () => () => ({ mount: () => undefined }),
    });
    jest.spyOn(console, "error").mockImplementation(() => undefined);
  });

  afterEach(() => {
    displaysOfTest
      .splice(0)
      .forEach((display) => unregisterCustomVizDisplay(display));
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
    jest.restoreAllMocks();
  });

  describe("when a request fails", () => {
    it("stops loading and shows the default visualization when the request for the list fails", async () => {
      const viz = setupPlugin();
      fetchMock.get(viz.listRoute("signed-token"), 500);

      renderWithProviders(
        <Embed name="embed" token="signed-token" display={viz.display} />,
      );

      await waitForReady("embed");
      expect(drawsCustomViz("embed")).toBe(false);
      expect(
        fetchMock.callHistory.calls(viz.listRoute("signed-token")),
      ).toHaveLength(1);
    });

    it("stops loading and shows the default visualization when the request for the code fails", async () => {
      const viz = setupPlugin();
      fetchMock.get(viz.listRoute("signed-token"), [
        viz.plugin("signed-token"),
      ]);
      fetchMock.get(viz.bundleRoute("signed-token"), 500);

      renderWithProviders(
        <Embed name="embed" token="signed-token" display={viz.display} />,
      );

      await waitForReady("embed");
      expect(drawsCustomViz("embed")).toBe(false);
      expect(
        fetchMock.callHistory.calls(viz.bundleRoute("signed-token")),
      ).toHaveLength(1);
    });
  });

  describe("when the embed doesn't draw a custom visualization", () => {
    it("asks for no list and no code in a guest embed of a built-in visualization", async () => {
      const viz = setupPlugin();
      fetchMock.get(viz.listRoute("signed-token"), [
        viz.plugin("signed-token"),
      ]);

      renderWithProviders(
        <Embed name="embed" token="signed-token" display="bar" />,
      );

      await waitForReady("embed");
      await fetchMock.callHistory.flush(true);
      expect(fetchMock.callHistory.calls()).toHaveLength(0);
    });

    it.each([
      {
        name: "a static embed",
        embed: { token: "signed-token", uuid: null },
      },
      {
        name: "a public link",
        embed: { token: null, uuid: "public-uuid" },
      },
    ])(
      "guard: asks for nothing in $name, which never shows a custom visualization",
      async ({ embed }) => {
        const viz = setupPlugin();
        fetchMock.get(viz.listRoute("signed-token"), [
          viz.plugin("signed-token"),
        ]);
        fetchMock.get("path:/api/ee/custom-viz-plugin/list", []);
        EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;

        renderWithProviders(
          <EmbeddingEntityContextProvider token={embed.token} uuid={embed.uuid}>
            <LoadingState name="embed" display={viz.display} />
          </EmbeddingEntityContextProvider>,
        );

        await waitForReady("embed");
        await fetchMock.callHistory.flush(true);
        expect(fetchMock.callHistory.calls()).toHaveLength(0);
      },
    );
  });

  describe("when embeds share the registry of the page", () => {
    it("keeps the display that another guest embed shows, and draws it in an embed whose list lacks it", async () => {
      const viz = setupPlugin();
      fetchMock.get(viz.listRoute("token-a"), [viz.plugin("token-a")]);
      const bundle = defer<string>();
      fetchMock.get(viz.bundleRoute("token-a"), bundle.promise);
      // an admin disabled the custom visualization after A loaded it
      fetchMock.get(viz.listRoute("token-b"), []);
      const renderEmbeds = (displayOfB: string) => (
        <>
          <Embed name="A" token="token-a" display={viz.display} />
          <Embed name="B" token="token-b" display={displayOfB} />
        </>
      );
      const { rerender } = renderWithProviders(renderEmbeds("table"));
      await waitForRequest(viz.bundleRoute("token-a"));
      bundle.resolve("bundle source");
      await waitForReady("A");
      await waitFor(() => expect(drawsCustomViz("A")).toBe(true));

      rerender(renderEmbeds(viz.display));

      await waitForRequest(viz.listRoute("token-b"));
      await waitFor(() => expect(drawsCustomViz("B")).toBe(true));
      await waitForReady("B");
      expect(drawsCustomViz("A")).toBe(true);
      expect(visualizations.has(viz.display)).toBe(true);
      expect(
        fetchMock.callHistory.calls(viz.bundleRoute("token-b")),
      ).toHaveLength(0);
    });

    it("guard: removes the display of a signed-in user once the plugin is gone from the list", async () => {
      const viz = setupPlugin();
      const userBundleUrl = `/api/ee/custom-viz-plugin/${viz.id}/bundle`;
      let installedPlugins = [
        createMockCustomVizPluginRuntime({
          id: viz.id,
          identifier: viz.display.slice("custom:".length),
          icon: null,
          bundle_url: userBundleUrl,
          bundle_hash: "first-hash",
        }),
      ];
      fetchMock.get(
        "path:/api/ee/custom-viz-plugin/list",
        () => installedPlugins,
      );
      const bundle = defer<string>();
      fetchMock.get(`path:${userBundleUrl}`, bundle.promise);
      const embed = <Embed name="embed" token={null} display={viz.display} />;
      const { unmount } = renderWithProviders(embed);
      await waitForRequest(`path:${userBundleUrl}`);
      bundle.resolve("bundle source");
      await waitFor(() => expect(drawsCustomViz("embed")).toBe(true));
      unmount();

      installedPlugins = [];
      renderWithProviders(embed);

      await waitFor(() => expect(drawsCustomViz("embed")).toBe(false));
      await waitForReady("embed");
      expect(visualizations.has(viz.display)).toBe(false);
    });
  });

  describe("when the token of a guest embed changes", () => {
    it("keeps the loaded display, and asks for the list with the new token", async () => {
      const viz = setupPlugin();
      fetchMock.get(viz.listRoute("old-token"), [viz.plugin("old-token")]);
      const bundle = defer<string>();
      fetchMock.get(viz.bundleRoute("old-token"), bundle.promise);
      // the new token's list lacks the plugin, as another guest's would
      fetchMock.get(viz.listRoute("new-token"), []);
      // two cards of one dashboard
      const renderCards = (token: string) => (
        <>
          <Embed name="first" token={token} display={viz.display} />
          <Embed name="second" token={token} display={viz.display} />
        </>
      );
      const { rerender } = renderWithProviders(renderCards("old-token"));
      await waitForRequest(viz.bundleRoute("old-token"));
      bundle.resolve("bundle source");
      await waitFor(() => expect(drawsCustomViz("first")).toBe(true));

      rerender(renderCards("new-token"));

      await waitForRequest(viz.listRoute("new-token"));
      await fetchMock.callHistory.flush(true);
      await waitForReady("first");
      await waitForReady("second");
      expect(drawsCustomViz("first")).toBe(true);
      expect(drawsCustomViz("second")).toBe(true);
      expect(visualizations.has(viz.display)).toBe(true);
    });

    it("asks for the list and the code with the new token, never with the expired one", async () => {
      const viz = setupPlugin();
      const expiredList = defer<number>();
      fetchMock.get(viz.listRoute("expired-token"), expiredList.promise);
      fetchMock.get(viz.bundleRoute("expired-token"), 400);
      fetchMock.get(viz.listRoute("new-token"), [viz.plugin("new-token")]);
      fetchMock.get(viz.bundleRoute("new-token"), "bundle source");
      const { rerender } = renderWithProviders(
        <Embed name="embed" token="expired-token" display={viz.display} />,
      );
      await waitForRequest(viz.listRoute("expired-token"));

      rerender(<Embed name="embed" token="new-token" display={viz.display} />);
      expiredList.resolve(400);

      await waitFor(() => expect(drawsCustomViz("embed")).toBe(true));
      expect(
        fetchMock.callHistory.calls(viz.bundleRoute("new-token")),
      ).toHaveLength(1);
      expect(
        fetchMock.callHistory.calls(viz.bundleRoute("expired-token")),
      ).toHaveLength(0);
    });
  });
});
