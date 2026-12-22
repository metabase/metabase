import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import {
  createMockCollection,
  createMockSearchResult,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { getInfoText } from "./get-info-text";

const OFFICIAL_COLLECTION_RESULT = createMockSearchResult({
  model: "collection",
  collection: createMockCollection({ authority_level: "official" }),
});

describe("getInfoText", () => {
  beforeEach(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({ official_collections: true }),
    });
    setupEnterpriseOnlyPlugin("official_collections");
  });

  it("labels official collection while synced content is not official", () => {
    expect(
      getInfoText(OFFICIAL_COLLECTION_RESULT, {
        isSyncedContentOfficial: false,
      }),
    ).toEqual({ label: "Official Collection" });
  });

  it("labels regular collection while synced content is official", () => {
    expect(
      getInfoText(OFFICIAL_COLLECTION_RESULT, {
        isSyncedContentOfficial: true,
      }),
    ).toEqual({ label: "Collection" });
  });
});
