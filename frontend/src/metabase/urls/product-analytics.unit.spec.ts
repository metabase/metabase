import { mockSettings } from "__support__/settings";

import { productAnalysis } from "./product-analytics";

describe("urls > product-analytics", () => {
  describe("productAnalysis", () => {
    it("returns the path of a saved analysis", () => {
      expect(productAnalysis(7)).toBe("/product-analysis/7");
    });

    it("returns the full link with the site URL", () => {
      mockSettings({ "site-url": "https://metabase.example.com" });

      expect(productAnalysis(7, { includeSiteUrl: true })).toBe(
        "https://metabase.example.com/product-analysis/7",
      );
    });
  });
});
