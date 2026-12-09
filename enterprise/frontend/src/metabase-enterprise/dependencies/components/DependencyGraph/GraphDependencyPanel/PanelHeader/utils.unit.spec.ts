import type { DependencyNode } from "metabase-types/api";
import {
  createMockCardDependencyNode,
  createMockCardDependencyNodeData,
  createMockHttpRequestSecretDependencyNode,
  createMockSegmentDependencyNode,
  createMockSegmentDependencyNodeData,
  createMockTableDependencyNode,
  createMockTableDependencyNodeData,
} from "metabase-types/api/mocks";

import { getHeaderLabel } from "./utils";

describe("getHeaderLabel", () => {
  it("should name the tests of a card as tests of it", () => {
    const node = createMockCardDependencyNode({
      data: createMockCardDependencyNodeData({ name: "Orders" }),
    });
    expect(getHeaderLabel(node, "question-test")).toBe(
      "Question tests of Orders",
    );
  });

  it("should name the tests of a segment as tests of it", () => {
    const node = createMockSegmentDependencyNode({
      data: createMockSegmentDependencyNodeData({ name: "Big orders" }),
    });
    expect(getHeaderLabel(node, "segment-test")).toBe("Tests of Big orders");
  });

  it("should name the tests that read a table as tests that use it", () => {
    const node = createMockTableDependencyNode({
      data: createMockTableDependencyNodeData({ display_name: "Orders" }),
    });
    expect(getHeaderLabel(node, "question-test")).toBe(
      "Question tests that use Orders",
    );
    expect(getHeaderLabel(node, "segment-test")).toBe("Tests that use Orders");
  });

  it.each<{ node: DependencyNode; expected: string }>([
    {
      node: createMockTableDependencyNode(),
      expected: "Data actions that use Table",
    },
    {
      node: createMockHttpRequestSecretDependencyNode(),
      expected: "HTTP actions that use crm_api_token",
    },
  ])(
    "should name the actions that use a $node.type node",
    ({ node, expected }) => {
      expect(getHeaderLabel(node, "action")).toBe(expected);
    },
  );
});
