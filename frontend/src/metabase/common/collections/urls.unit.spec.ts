import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { reinitialize } from "metabase/plugins";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { getCollectionLocationUrl } from "./urls";

describe("getCollectionLocationUrl", () => {
  beforeEach(() => {
    reinitialize();
  });

  it("opens data actions folder on the Data actions tab with its path expanded", () => {
    const collection = createMockCollection({
      id: 12,
      namespace: "data-actions",
      location: "/10/",
    });

    expect(getCollectionLocationUrl(collection)).toBe(
      "/data-studio/actions?expandedId=10&expandedId=12",
    );
  });

  it("opens snippet folder on the SQL snippets tab with its path expanded", () => {
    const collection = createMockCollection({
      id: 12,
      namespace: "snippets",
      location: "/10/",
    });

    expect(getCollectionLocationUrl(collection)).toBe(
      "/data-studio/snippets?expandedId=10&expandedId=12",
    );
  });

  it("opens Semantic layer folder with its whole path expanded", () => {
    mockSettings({
      "token-features": createMockTokenFeatures({ library: true }),
    });
    setupEnterpriseOnlyPlugin("library");
    const collection = createMockCollection({
      id: 12,
      type: "library-metrics",
      location: "/7/9/",
    });

    expect(getCollectionLocationUrl(collection)).toBe(
      "/data-studio/library?expandedId=7&expandedId=9&expandedId=12",
    );
  });

  it("opens Library Dashboards folder in the main app", () => {
    mockSettings({
      "token-features": createMockTokenFeatures({ library: true }),
    });
    setupEnterpriseOnlyPlugin("library");
    const collection = createMockCollection({
      id: 12,
      name: "Sales",
      type: "library-dashboards",
      location: "/7/10/",
    });

    expect(getCollectionLocationUrl(collection)).toBe("/collection/12-sales");
  });

  it("opens regular collection in the main app", () => {
    const collection = createMockCollection({ id: 12, name: "Sales" });

    expect(getCollectionLocationUrl(collection)).toBe("/collection/12-sales");
  });
});
