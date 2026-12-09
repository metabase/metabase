import {
  REQUEST_DISCOUNT,
  TAG_ISSUES,
} from "embedding-sdk-bundle/test/mocks/http-action";

import { getActionParametersError } from "./action-parameters";

describe("getActionParametersError for an HTTP action", () => {
  it.each([
    { parameters: { ids: [1, 2], kinds: ["bug"] }, error: null },
    { parameters: { ids: [] }, error: null },
    {
      parameters: { ids: [1, "x"] },
      error: '"ids" must be a list of number values',
    },
    { parameters: { ids: 1 }, error: '"ids" must be a list of number values' },
    {
      parameters: { ids: [1], kinds: ["story"] },
      error: '"kinds" must be one of bug, task',
    },
    {
      parameters: { ids: [1], priority: "mid" },
      error: '"priority" must be one of low, high',
    },
    { parameters: { ids: [1], priority: "low" }, error: null },
    {
      parameters: { ids: [1], title: 1 },
      error: '"title" must be a string value',
    },
    { parameters: { kinds: ["bug"] }, error: '"ids" is required' },
  ])("$parameters: $error", ({ parameters, error }) => {
    expect(getActionParametersError(TAG_ISSUES, parameters)).toBe(error);
  });

  it("refuses a hidden parameter, whose value is fixed", () => {
    expect(
      getActionParametersError(REQUEST_DISCOUNT, { deal_id: 1, source: "x" }),
    ).toBe('"source" is not a parameter of the action');
  });
});
