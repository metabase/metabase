import { api } from "metabase/api/client";
import { EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG } from "metabase/embedding-sdk/config";
import { defer } from "metabase/utils/promise";
import { getPluginAssetUrl } from "metabase/visualizations/custom-visualizations/custom-viz-utils";

import { getSdkSandboxMode, sdkCustomVizAssetManager } from "./initialize";

describe("getSdkSandboxMode", () => {
  afterEach(() => {
    EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.isSimpleEmbedding = false;
  });

  it('returns "hosted" when running as EAJS (simple embedding)', () => {
    EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.isSimpleEmbedding = true;
    expect(getSdkSandboxMode()).toBe("hosted");
  });

  it('returns "blank" for the react-sdk npm package without a sandbox url', () => {
    EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.isSimpleEmbedding = false;
    expect(getSdkSandboxMode()).toBe("blank");
  });

  it("returns the sandbox url for the react-sdk npm package when it is passed", () => {
    EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.isSimpleEmbedding = false;
    expect(getSdkSandboxMode("/metabase-sandbox.html")).toEqual({
      iframeSrc: "/metabase-sandbox.html",
    });
  });

  it('ignores the sandbox url and returns "hosted" when running as EAJS', () => {
    EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.isSimpleEmbedding = true;
    expect(getSdkSandboxMode("/metabase-sandbox.html")).toBe("hosted");
  });
});

const okResponse = () =>
  // Unjustified type cast. FIXME
  ({
    ok: true,
    blob: async () => new Blob(["<svg/>"], { type: "image/svg+xml" }),
  }) as Response;

describe("sdkCustomVizAssetManager", () => {
  const createObjectURL = jest.fn(() => "blob:fake");
  const revokeObjectURL = jest.fn();

  beforeAll(() => {
    global.URL.createObjectURL = createObjectURL;
    global.URL.revokeObjectURL = revokeObjectURL;
  });

  beforeEach(() => {
    jest.restoreAllMocks();
    createObjectURL.mockClear().mockReturnValue("blob:fake");
    revokeObjectURL.mockClear();
  });

  it("fetches the asset with auth and returns a same-origin blob: URL", async () => {
    const fetchSpy = jest.spyOn(api, "fetch").mockResolvedValue(okResponse());

    const url = await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      1,
      "icon.svg",
    );

    expect(fetchSpy).toHaveBeenCalledWith({
      method: "GET",
      url: "/api/ee/custom-viz-plugin/1/asset",
      params: { path: "icon.svg" },
    });
    expect(createObjectURL).toHaveBeenCalledTimes(1);
    expect(url).toBe("blob:fake");
  });

  it("reuses the cached blob on re-resolve, without refetching or revoking", async () => {
    const fetchSpy = jest.spyOn(api, "fetch").mockResolvedValue(okResponse());
    createObjectURL.mockReturnValue("blob:cached");

    const first = await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      7,
      "icon.svg",
    );
    const second = await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      7,
      "icon.svg",
    );

    expect(first).toBe("blob:cached");
    expect(second).toBe("blob:cached");
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    expect(createObjectURL).toHaveBeenCalledTimes(1);
    expect(revokeObjectURL).not.toHaveBeenCalled();
  });

  it("falls back to the plain asset URL when the fetch rejects", async () => {
    jest.spyOn(api, "fetch").mockRejectedValue(new Error("network"));

    const url = await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      2,
      "icon.svg",
    );

    expect(url).toBe(getPluginAssetUrl(2, "icon.svg"));
    expect(createObjectURL).not.toHaveBeenCalled();
  });

  it("falls back to the plain asset URL on a non-ok response", async () => {
    // A 404 with a usable blob(): proves the fallback comes from the !res.ok
    // check. If it were missing, the code would read blob() and build a url.
    jest.spyOn(api, "fetch").mockResolvedValue({
      ok: false,
      status: 404,
      blob: async () => new Blob(["<svg/>"], { type: "image/svg+xml" }),
    } as Response);

    const url = await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      3,
      "icon.svg",
    );

    expect(url).toBe(getPluginAssetUrl(3, "icon.svg"));
    expect(createObjectURL).not.toHaveBeenCalled();
  });

  it("does not publish an asset released during its download", async () => {
    const oldResponse = defer<Response>();
    jest
      .spyOn(api, "fetch")
      .mockReturnValueOnce(oldResponse.promise)
      .mockResolvedValueOnce(okResponse());
    createObjectURL.mockReturnValueOnce("blob:replacement");

    const oldAsset = sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      10,
      "old.svg",
    );
    sdkCustomVizAssetManager.releaseCustomVizAsset(10);
    const newAsset = sdkCustomVizAssetManager.resolveCustomVizAssetUrl(
      10,
      "new.svg",
    );
    expect(await newAsset).toBe("blob:replacement");

    oldResponse.resolve(okResponse());
    expect(await oldAsset).toBeUndefined();
    sdkCustomVizAssetManager.releaseCustomVizAsset(10);
    expect(createObjectURL).toHaveBeenCalledTimes(1);
    expect(revokeObjectURL).toHaveBeenCalledTimes(1);
    expect(revokeObjectURL).toHaveBeenCalledWith("blob:replacement");
  });

  it("release revokes the stored blob for the plugin", async () => {
    jest.spyOn(api, "fetch").mockResolvedValue(okResponse());
    createObjectURL.mockReturnValue("blob:to-release");

    await sdkCustomVizAssetManager.resolveCustomVizAssetUrl(9, "icon.svg");
    sdkCustomVizAssetManager.releaseCustomVizAsset(9);

    expect(revokeObjectURL).toHaveBeenCalledWith("blob:to-release");
  });
});
