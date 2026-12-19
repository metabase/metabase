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

  it("names the model of an action of a model", () => {
    expect(
      getInfoText(
        createMockSearchResult({
          model: "action",
          model_id: 1,
          model_name: "Orders model",
        }),
        { isSyncedContentOfficial: false },
      ),
    ).toEqual({ label: "Orders model" });
  });

  it("links an action without a model to its data actions folder", () => {
    expect(
      getInfoText(
        createMockSearchResult({
          model: "action",
          model_id: null,
          collection: createMockCollection({ id: 5, name: "Folder" }),
        }),
        { isSyncedContentOfficial: false },
      ),
    ).toEqual({
      label: "Folder",
      link: "/data-studio/actions?expandedId=5",
    });
  });

  it("links an action in the data actions root to the data actions page", () => {
    expect(
      getInfoText(
        createMockSearchResult({
          model: "action",
          model_id: null,
          collection: createMockCollection({ id: "root", name: "Root" }),
        }),
        { isSyncedContentOfficial: false },
      ),
    ).toEqual({ label: "Data actions", link: "/data-studio/actions" });
  });
});
