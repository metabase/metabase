import type { DependencyNode } from "metabase-types/api";
import {
  createMockHttpRequestSecretDependencyNode,
  createMockTableDependencyNode,
} from "metabase-types/api/mocks";

import { getHeaderLabel } from "./utils";

describe("getHeaderLabel", () => {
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
