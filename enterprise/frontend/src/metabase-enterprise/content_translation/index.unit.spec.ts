import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import { isEmbedPreview } from "metabase/embedding/config";

import { dictionaryEndpointStore } from "./constants";

import { initializePlugin } from "./index";

jest.mock("metabase/embedding/config", () => ({
  isEmbedPreview: jest.fn(() => false),
}));
jest.mock("metabase-enterprise/settings", () => ({
  hasPremiumFeature: () => true,
}));

describe("embed preview translation dictionary", () => {
  afterEach(() => {
    jest.restoreAllMocks();
    dictionaryEndpointStore.setEndpoint(null);
  });

  it.each([true, false])(
    "selects the dictionary endpoint for embed preview=%s",
    (preview) => {
      jest.mocked(isEmbedPreview).mockReturnValue(preview);
      const setEndpoint = jest.spyOn(dictionaryEndpointStore, "setEndpoint");
      initializePlugin();
      PLUGIN_CONTENT_TRANSLATION.setEndpointsForStaticEmbedding("token");
      expect(setEndpoint).toHaveBeenCalledWith(
        preview
          ? "/api/ee/content-translation/dictionary"
          : "/api/ee/content-translation/dictionary/token",
      );
    },
  );
});
