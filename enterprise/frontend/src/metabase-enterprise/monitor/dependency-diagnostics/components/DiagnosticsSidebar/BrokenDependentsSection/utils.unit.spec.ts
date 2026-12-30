import { createMockCardDependencyNode } from "metabase-types/api/mocks";

import { getDefaultSortOptions, getListRequest } from "./utils";

describe("getListRequest", () => {
  it("should send the card types of cards and of card tests apart", () => {
    const request = getListRequest(
      createMockCardDependencyNode(),
      {
        groupTypes: ["question", "model-test", "table"],
        includePersonalCollections: false,
      },
      getDefaultSortOptions(),
    );
    expect(request).toMatchObject({
      "dependent-types": ["card", "card-test", "table"],
      "dependent-card-types": ["question"],
      "dependent-card-test-types": ["model"],
    });
  });
});
