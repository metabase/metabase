import { createMockProductAnalysis } from "metabase-types/api/mocks";

import { buildAnalysisCard } from "./analysis-card";

describe("buildAnalysisCard", () => {
  it("stores the analysis in the card", () => {
    const productAnalysis = createMockProductAnalysis({ granularity: "week" });

    const card = buildAnalysisCard({
      name: "Weekly habit",
      productAnalysis,
      display: "bar",
      vizSettings: { "graph.dimensions": ["periods"] },
    });

    expect(card).toEqual({
      name: "Weekly habit",
      type: "product-analysis",
      display: "bar",
      visualization_settings: { "graph.dimensions": ["periods"] },
      product_analysis: productAnalysis,
    });
  });
});
