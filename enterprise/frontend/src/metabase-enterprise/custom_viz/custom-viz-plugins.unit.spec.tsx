import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { EmbeddingEntityContextProvider } from "metabase/embedding/context";
import { visualizations } from "metabase/viz-core";
import type { CustomVizPluginRuntime } from "metabase-types/api";
import { createMockCustomVizPluginRuntime } from "metabase-types/api/mocks";
import { isCustomVizDisplay } from "metabase-types/guards/visualization";

import {
  unregisterCustomVizDisplay,
  useAutoLoadCustomVizPlugin,
} from "./custom-viz-plugins";
import { createPluginSandbox } from "./sandbox";

jest.mock("./sandbox", () => ({ createPluginSandbox: jest.fn() }));

const GUEST_LIST_ROUTE =
  "path:/api/ee/custom-viz-plugin/guest/signed-token/list";

interface SetupOpts {
  isEmbeddingSdk: boolean;
  display: string;
  token?: string | null;
  uuid?: string | null;
  guestListResponse?: CustomVizPluginRuntime[] | number;
}

function setup({
  isEmbeddingSdk,
  display,
  token = null,
  uuid = null,
  guestListResponse = [],
}: SetupOpts) {
  EMBEDDING_SDK_CONFIG.isEmbeddingSdk = isEmbeddingSdk;
  fetchMock.get(GUEST_LIST_ROUTE, guestListResponse);
  fetchMock.get("path:/api/ee/custom-viz-plugin/list", []);

  renderWithProviders(
    <EmbeddingEntityContextProvider token={token} uuid={uuid}>
      <LoadingState display={display} />
    </EmbeddingEntityContextProvider>,
  );
}

function LoadingState({ display }: { display: string }) {
  const { loading } = useAutoLoadCustomVizPlugin(display);
  return (
    <>
      <div>{loading ? "loading" : "ready"}</div>
      <div>
        {isCustomVizDisplay(display) && visualizations.has(display)
          ? "custom chart"
          : "default chart"}
      </div>
    </>
  );
}

describe("useAutoLoadCustomVizPlugin in embeds without a user", () => {
  beforeEach(() => {
    setupEnterprisePlugins();
  });

  afterEach(() => {
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
  });

  it("asks for the plugins of the token in a guest embed", async () => {
    setup({
      isEmbeddingSdk: true,
      token: "signed-token",
      display: "custom:demo-viz",
    });

    expect(await screen.findByText("ready")).toBeInTheDocument();
    await waitFor(() => {
      expect(fetchMock.callHistory.calls()).toHaveLength(1);
    });
    expect(fetchMock.callHistory.calls(GUEST_LIST_ROUTE)).toHaveLength(1);
  });

  it("stops loading when the plugin list of a guest embed fails", async () => {
    setup({
      isEmbeddingSdk: true,
      token: "signed-token",
      display: "custom:demo-viz",
      guestListResponse: 500,
    });

    await waitFor(() => {
      expect(fetchMock.callHistory.calls(GUEST_LIST_ROUTE)).toHaveLength(1);
    });
    expect(await screen.findByText("ready")).toBeInTheDocument();
  });

  it.each([
    {
      name: "a guest embed that shows a built-in visualization",
      options: { isEmbeddingSdk: true, token: "signed-token", display: "bar" },
    },
    {
      name: "a legacy static embed",
      options: {
        isEmbeddingSdk: false,
        token: "signed-token",
        display: "custom:demo-viz",
      },
    },
    {
      name: "a public link",
      options: {
        isEmbeddingSdk: false,
        uuid: "public-uuid",
        display: "custom:demo-viz",
      },
    },
  ])("requests nothing in $name", async ({ options }) => {
    setup(options);

    expect(await screen.findByText("ready")).toBeInTheDocument();
    expect(fetchMock.callHistory.calls()).toHaveLength(0);
  });
});

describe("useAutoLoadCustomVizPlugin when embeds share the registry of the page", () => {
  const DISPLAY = "custom:shared-viz";
  const USER_LIST_ROUTE = "path:/api/ee/custom-viz-plugin/list";
  const USER_BUNDLE_URL = "/api/ee/custom-viz-plugin/911/bundle";
  const GUEST_BUNDLE_URL =
    "/api/ee/custom-viz-plugin/guest/signed-token/911/bundle";
  const OTHER_GUEST_LIST_ROUTE =
    "path:/api/ee/custom-viz-plugin/guest/other-token/list";

  const OTHER_GUEST_BUNDLE_URL =
    "/api/ee/custom-viz-plugin/guest/other-token/911/bundle";

  function createPlugin(bundleUrl: string, bundleHash = "first-hash") {
    return createMockCustomVizPluginRuntime({
      id: 911,
      identifier: "shared-viz",
      icon: null,
      bundle_url: bundleUrl,
      bundle_hash: bundleHash,
    });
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
        <section aria-label={name}>
          <LoadingState display={display} />
        </section>
      </EmbeddingEntityContextProvider>
    );
  }

  function findReadyEmbed(name: string) {
    return within(screen.getByRole("region", { name })).findByText("ready");
  }

  beforeEach(() => {
    setupEnterprisePlugins();
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;
    jest.mocked(createPluginSandbox).mockResolvedValue({
      evaluate: () => () => ({ mount: () => undefined }),
    });
  });

  afterEach(() => {
    unregisterCustomVizDisplay(DISPLAY);
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
  });

  it("keeps the display that another guest embed on the page shows", async () => {
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(
      `path:${GUEST_BUNDLE_URL}`,
      { source: "bundle source" },
      { delay: 40 },
    );
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, []);
    const renderEmbeds = (otherDisplay: string) => (
      <>
        <Embed name="first" token="signed-token" display={DISPLAY} />
        <Embed name="second" token="other-token" display={otherDisplay} />
      </>
    );
    const { rerender } = renderWithProviders(renderEmbeds("table"));
    expect(await findReadyEmbed("first")).toBeInTheDocument();
    expect(visualizations.has(DISPLAY)).toBe(true);

    rerender(renderEmbeds(DISPLAY));

    await waitFor(() => {
      expect(fetchMock.callHistory.calls(OTHER_GUEST_LIST_ROUTE)).toHaveLength(
        1,
      );
    });
    expect(await findReadyEmbed("second")).toBeInTheDocument();
    expect(visualizations.has(DISPLAY)).toBe(true);
  });

  it("keeps showing a guest's display after another guest embed loads a newer bundle of it", async () => {
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(
      `path:${GUEST_BUNDLE_URL}`,
      { source: "first bundle" },
      { delay: 40 },
    );
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, [
      createPlugin(OTHER_GUEST_BUNDLE_URL, "second-hash"),
    ]);
    fetchMock.get(
      `path:${OTHER_GUEST_BUNDLE_URL}`,
      { source: "new bundle" },
      { delay: 40 },
    );
    const renderEmbeds = (otherDisplay: string) => (
      <>
        <Embed name="first" token="signed-token" display={DISPLAY} />
        <Embed name="second" token="other-token" display={otherDisplay} />
      </>
    );
    const { rerender } = renderWithProviders(renderEmbeds("table"));
    expect(await findReadyEmbed("first")).toBeInTheDocument();

    rerender(renderEmbeds(DISPLAY));
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(`path:${OTHER_GUEST_BUNDLE_URL}`),
      ).toHaveLength(1);
    });
    expect(await findReadyEmbed("second")).toBeInTheDocument();
    rerender(renderEmbeds(DISPLAY));

    expect(await findReadyEmbed("first")).toBeInTheDocument();
  });

  it("removes the display when a guest's new token no longer lists the plugin", async () => {
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(
      `path:${GUEST_BUNDLE_URL}`,
      { source: "bundle source" },
      { delay: 40 },
    );
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, []);
    // two cards of one dashboard
    const renderEmbeds = (token: string) => (
      <>
        <Embed name="first" token={token} display={DISPLAY} />
        <Embed name="second" token={token} display={DISPLAY} />
      </>
    );
    const { rerender } = renderWithProviders(renderEmbeds("signed-token"));
    expect(await findReadyEmbed("first")).toBeInTheDocument();
    expect(await findReadyEmbed("second")).toBeInTheDocument();
    expect(visualizations.has(DISPLAY)).toBe(true);

    rerender(renderEmbeds("other-token"));

    await waitFor(() => {
      expect(visualizations.has(DISPLAY)).toBe(false);
    });
    expect(await findReadyEmbed("first")).toBeInTheDocument();
    expect(await findReadyEmbed("second")).toBeInTheDocument();
  });

  it.each([
    { name: "gets a new token without the plugin", secondToken: "empty-token" },
    { name: "leaves the page", secondToken: null },
  ])(
    "stops drawing a disabled plugin in one guest embed once the other $name",
    async ({ secondToken }) => {
      fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
      fetchMock.get(
        `path:${GUEST_BUNDLE_URL}`,
        { source: "bundle source" },
        { delay: 40 },
      );
      fetchMock.get(OTHER_GUEST_LIST_ROUTE, []);
      fetchMock.get(
        "path:/api/ee/custom-viz-plugin/guest/empty-token/list",
        [],
      );
      const renderEmbeds = (first: string, second: string | null) => (
        <>
          <Embed name="first" token={first} display={DISPLAY} />
          {second && <Embed name="second" token={second} display={DISPLAY} />}
        </>
      );
      const { rerender } = renderWithProviders(
        renderEmbeds("signed-token", "signed-token"),
      );
      expect(await findReadyEmbed("first")).toBeInTheDocument();
      expect(await findReadyEmbed("second")).toBeInTheDocument();

      rerender(renderEmbeds("other-token", "signed-token"));
      await waitFor(() => {
        expect(
          fetchMock.callHistory.calls(OTHER_GUEST_LIST_ROUTE),
        ).toHaveLength(1);
      });
      expect(await findReadyEmbed("first")).toBeInTheDocument();
      rerender(renderEmbeds("other-token", secondToken));

      const firstEmbed = within(screen.getByRole("region", { name: "first" }));
      expect(await firstEmbed.findByText("default chart")).toBeInTheDocument();
      expect(await findReadyEmbed("first")).toBeInTheDocument();
    },
  );

  it("stops drawing a disabled plugin again when a guest embed returns to earlier tokens", async () => {
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(
      `path:${GUEST_BUNDLE_URL}`,
      { source: "bundle source" },
      { delay: 40 },
    );
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, []);
    const renderEmbed = (token: string) => (
      <Embed name="first" token={token} display={DISPLAY} />
    );
    const { rerender } = renderWithProviders(renderEmbed("signed-token"));
    expect(await screen.findByText("custom chart")).toBeInTheDocument();
    rerender(renderEmbed("other-token"));
    expect(await screen.findByText("default chart")).toBeInTheDocument();
    rerender(renderEmbed("signed-token"));
    expect(await screen.findByText("custom chart")).toBeInTheDocument();
    expect(await findReadyEmbed("first")).toBeInTheDocument();

    rerender(renderEmbed("other-token"));

    expect(await screen.findByText("default chart")).toBeInTheDocument();
    expect(await findReadyEmbed("first")).toBeInTheDocument();
  });

  it("shows a plugin in both guest embeds when they load two versions of it at once", async () => {
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(
      `path:${GUEST_BUNDLE_URL}`,
      { source: "first bundle" },
      { delay: 40 },
    );
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, [
      createPlugin(OTHER_GUEST_BUNDLE_URL, "second-hash"),
    ]);
    fetchMock.get(
      `path:${OTHER_GUEST_BUNDLE_URL}`,
      { source: "new bundle" },
      { delay: 200 },
    );

    renderWithProviders(
      <>
        <Embed name="first" token="signed-token" display={DISPLAY} />
        <Embed name="second" token="other-token" display={DISPLAY} />
      </>,
    );

    expect(await findReadyEmbed("second")).toBeInTheDocument();
    expect(await findReadyEmbed("first")).toBeInTheDocument();
    expect(screen.getAllByText("custom chart")).toHaveLength(2);
  });

  it("loads a guest's plugin with its own token when the shared request of another guest fails", async () => {
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    fetchMock.get(GUEST_LIST_ROUTE, [createPlugin(GUEST_BUNDLE_URL)]);
    fetchMock.get(`path:${GUEST_BUNDLE_URL}`, 400, { delay: 40 });
    fetchMock.get(OTHER_GUEST_LIST_ROUTE, [
      createPlugin(OTHER_GUEST_BUNDLE_URL),
    ]);
    fetchMock.get(
      `path:${OTHER_GUEST_BUNDLE_URL}`,
      { source: "bundle" },
      { delay: 40 },
    );

    renderWithProviders(
      <>
        <Embed name="first" token="signed-token" display={DISPLAY} />
        <Embed name="second" token="other-token" display={DISPLAY} />
      </>,
    );

    await waitFor(() => {
      expect(visualizations.has(DISPLAY)).toBe(true);
    });
    expect(await findReadyEmbed("second")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:${GUEST_BUNDLE_URL}`),
    ).toHaveLength(1);
  });

  it("removes the display when the plugin is gone from the list of a signed-in user", async () => {
    let installedPlugins = [createPlugin(USER_BUNDLE_URL)];
    fetchMock.get(USER_LIST_ROUTE, () => installedPlugins);
    fetchMock.get(`path:${USER_BUNDLE_URL}`, "bundle source", { delay: 40 });
    const embed = <Embed name="embed" token={null} display={DISPLAY} />;
    const { unmount } = renderWithProviders(embed);
    expect(await findReadyEmbed("embed")).toBeInTheDocument();
    expect(visualizations.has(DISPLAY)).toBe(true);
    unmount();

    installedPlugins = [];
    renderWithProviders(embed);

    expect(await findReadyEmbed("embed")).toBeInTheDocument();
    expect(visualizations.has(DISPLAY)).toBe(false);
  });
});
