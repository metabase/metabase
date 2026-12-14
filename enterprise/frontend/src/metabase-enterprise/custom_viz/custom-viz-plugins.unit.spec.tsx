import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { EmbeddingEntityContextProvider } from "metabase/embedding/context";

import { useAutoLoadCustomVizPlugin } from "./custom-viz-plugins";

const GUEST_LIST_ROUTE =
  "path:/api/ee/custom-viz-plugin/guest/signed-token/list";

interface SetupOpts {
  isEmbeddingSdk: boolean;
  display: string;
  token?: string | null;
  uuid?: string | null;
}

function setup({
  isEmbeddingSdk,
  display,
  token = null,
  uuid = null,
}: SetupOpts) {
  EMBEDDING_SDK_CONFIG.isEmbeddingSdk = isEmbeddingSdk;
  fetchMock.get(GUEST_LIST_ROUTE, []);
  fetchMock.get("path:/api/ee/custom-viz-plugin/list", []);

  renderWithProviders(
    <EmbeddingEntityContextProvider token={token} uuid={uuid}>
      <LoadingState display={display} />
    </EmbeddingEntityContextProvider>,
  );
}

function LoadingState({ display }: { display: string }) {
  const { loading } = useAutoLoadCustomVizPlugin(display);
  return <div>{loading ? "loading" : "ready"}</div>;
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
