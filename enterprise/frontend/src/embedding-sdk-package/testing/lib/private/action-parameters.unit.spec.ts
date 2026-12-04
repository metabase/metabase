import type { HttpActionDefinition } from "embedding-sdk-package/hooks/public/use-action/types";

import { getActionParametersError } from "./action-parameters";

const TAG_ISSUES: HttpActionDefinition = {
  type: "http-action",
  entityId: "tagIssues000000000001",
  name: "tagIssues",
  parameters: {
    ids: {
      type: "list",
      items: { type: "integer", jsType: "number" },
      required: true,
    },
    kinds: {
      type: "list",
      items: { type: "enum", jsType: "string", values: ["bug", "task"] },
    },
    priority: {
      type: "enum",
      jsType: "string",
      values: ["low", "high"],
    },
    title: { type: "string", jsType: "string" },
  },
  result: {},
};

describe("getActionParametersError for an HTTP action", () => {
  it("accepts lists of values of the item type, including an empty one", () => {
    expect(
      getActionParametersError(TAG_ISSUES, { ids: [1, 2], kinds: ["bug"] }),
    ).toBeNull();
    expect(getActionParametersError(TAG_ISSUES, { ids: [] })).toBeNull();
  });

  it("refuses a list with an item of another type", () => {
    expect(getActionParametersError(TAG_ISSUES, { ids: [1, "x"] })).toBe(
      '"ids" must be a list of number values',
    );
  });

  it("refuses a value that is not a list", () => {
    expect(getActionParametersError(TAG_ISSUES, { ids: 1 })).toBe(
      '"ids" must be a list of number values',
    );
  });

  it("refuses a list item that is not one of the enum's values", () => {
    expect(
      getActionParametersError(TAG_ISSUES, { ids: [1], kinds: ["story"] }),
    ).toBe('"kinds" must be one of bug, task');
  });

  it("refuses a scalar enum value that is not one of its values", () => {
    expect(
      getActionParametersError(TAG_ISSUES, { ids: [1], priority: "mid" }),
    ).toBe('"priority" must be one of low, high');
    expect(
      getActionParametersError(TAG_ISSUES, { ids: [1], priority: "low" }),
    ).toBeNull();
  });

  it("keeps refusing a scalar of another type and a missing required list", () => {
    expect(getActionParametersError(TAG_ISSUES, { ids: [1], title: 1 })).toBe(
      '"title" must be a string value',
    );
    expect(getActionParametersError(TAG_ISSUES, { kinds: ["bug"] })).toBe(
      '"ids" is required',
    );
  });
});
