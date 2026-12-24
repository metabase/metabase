import fetchMock from "fetch-mock";

import {
  PLUGIN_API,
  api,
  reinitializeRequestHandlers,
} from "metabase/api/client";

import {
  addPreviewTokenHeader,
  installPreviewFetch,
  setPreviewToken,
} from "./preview-requests";

const READ_ONLY_REFUSAL = {
  message: "This preview is read-only, so nothing can be changed.",
  "error-code": "preview-read-only",
};

function setup() {
  const onWriteRefused = jest.fn<void, []>();
  const onItemMissing = jest.fn<void, [string]>();
  const uninstall = installPreviewFetch({ onWriteRefused, onItemMissing });

  return { onWriteRefused, onItemMissing, uninstall };
}

describe("preview requests", () => {
  afterEach(() => {
    reinitializeRequestHandlers();
    fetchMock.removeRoutes().clearHistory();
  });

  it("sends a request of the API client with the token header, and every request without cookies", async () => {
    PLUGIN_API.onBeforeRequestHandlers.setEmbeddingRequestAuthHeaders =
      addPreviewTokenHeader;
    setPreviewToken("mbpv_a");
    const { uninstall } = setup();
    fetchMock.get("path:/api/card/7", {});
    fetchMock.get("path:/api/tiles/1", {});

    await api.request({ method: "GET", url: "/api/card/7" });
    await window.fetch("/api/tiles/1", { credentials: "include" });

    const apiClientCall = fetchMock.callHistory.lastCall("path:/api/card/7");
    expect(apiClientCall?.options.headers).toMatchObject({
      "x-metabase-preview-token": "mbpv_a",
    });
    expect(apiClientCall?.options.credentials).toBe("omit");
    expect(
      fetchMock.callHistory.lastCall("path:/api/tiles/1")?.options.credentials,
    ).toBe("omit");
    uninstall();
  });

  it("keeps the person's answers out of the browser's cache, which the admin's page shares", async () => {
    const { uninstall } = setup();
    fetchMock.get("path:/api/user/current", {});

    await window.fetch("/api/user/current");

    expect(
      fetchMock.callHistory.lastCall("path:/api/user/current")?.options.cache,
    ).toBe("no-store");
    uninstall();
  });

  it.each([
    ["/api/card/9", "question/9"],
    ["/api/collection/9/items", "collection/9"],
    ["/api/dashboard/9/query_metadata", "dashboard/9"],
  ])("reports a 404 from %s as the missing item %s", async (path, item) => {
    const { onItemMissing, uninstall } = setup();
    fetchMock.get(`path:${path}`, 404);

    await window.fetch(path);

    expect(onItemMissing).toHaveBeenCalledWith(item);
    uninstall();
  });

  it("reports a missing item of an instance on a subpath", async () => {
    window.MetabaseRoot = "/metabase/";
    const { onItemMissing, uninstall } = setup();
    fetchMock.get("path:/metabase/api/dashboard/9", 404);

    await window.fetch("/metabase/api/dashboard/9");

    expect(onItemMissing).toHaveBeenCalledWith("dashboard/9");
    uninstall();
    window.MetabaseRoot = undefined;
  });

  it("reports no missing item for a refused item or a 404 under an item", async () => {
    const { onItemMissing, uninstall } = setup();
    fetchMock.get("path:/api/dashboard/9", 403);
    fetchMock.get("path:/api/card/9/params/a/values", 404);

    await window.fetch("/api/dashboard/9");
    await window.fetch("/api/card/9/params/a/values");

    expect(onItemMissing).not.toHaveBeenCalled();
    uninstall();
  });

  it("stays quiet about the refused recent item request of an instance on a subpath", async () => {
    const { onWriteRefused, uninstall } = setup();
    fetchMock.post("path:/metabase/api/activity/recents", {
      status: 403,
      body: READ_ONLY_REFUSAL,
    });

    await window.fetch("/metabase/api/activity/recents", { method: "POST" });

    expect(onWriteRefused).not.toHaveBeenCalled();
    uninstall();
  });

  it("stays quiet about any other refusal", async () => {
    const { onWriteRefused, uninstall } = setup();
    fetchMock.get("path:/api/secret", {
      status: 403,
      body: { message: "You don't have permissions to do that." },
    });

    await window.fetch("/api/secret");

    expect(onWriteRefused).not.toHaveBeenCalled();
    uninstall();
  });
});
