import type { CardType } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { getVerifyCardTitle } from "./utils";

describe("getVerifyCardTitle", () => {
  it.each<[CardType, string]>([
    ["question", "Verify this question"],
    ["model", "Verify this model"],
    ["metric", "Verify this metric"],
    ["product-analysis", "Verify this analysis"],
  ])("names a %s", (type, title) => {
    expect(getVerifyCardTitle(createMockCard({ type }))).toBe(title);
  });
});
