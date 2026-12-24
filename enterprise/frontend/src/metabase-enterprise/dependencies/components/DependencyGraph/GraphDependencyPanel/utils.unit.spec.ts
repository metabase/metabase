import { createMockCardDependencyNode } from "metabase-types/api/mocks";

import {
  canFilter,
  getDefaultFilterOptions,
  getDefaultSortOptions,
  getListRequest,
} from "./utils";

describe("getListRequest", () => {
  const node = createMockCardDependencyNode();

  it("should filter cards by their type", () => {
    const request = getListRequest(
      node,
      "model",
      undefined,
      getDefaultFilterOptions(),
      getDefaultSortOptions("model"),
    );
    expect(request["dependent-types"]).toEqual(["card"]);
    expect(request["dependent-card-types"]).toEqual(["model"]);
    expect(request["dependent-card-test-types"]).toBeUndefined();
  });

  it("should filter card tests by the type of their card", () => {
    const request = getListRequest(
      node,
      "model-test",
      undefined,
      getDefaultFilterOptions(),
      getDefaultSortOptions("model-test"),
    );
    expect(request["dependent-types"]).toEqual(["card-test"]);
    expect(request["dependent-card-types"]).toBeUndefined();
    expect(request["dependent-card-test-types"]).toEqual(["model"]);
  });
});

describe("canFilter", () => {
  it.each([
    "question-test",
    "model-test",
    "metric-test",
    "action-test",
  ] as const)(
    "should offer the filters for %s, whose subject sits in a collection",
    (groupType) => {
      expect(canFilter(groupType)).toBe(true);
    },
  );
});
