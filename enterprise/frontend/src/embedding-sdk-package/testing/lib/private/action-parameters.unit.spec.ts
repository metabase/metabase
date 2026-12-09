import {
  REQUEST_DISCOUNT,
  TAG_ISSUES,
} from "embedding-sdk-bundle/test/mocks/http-action";

import { getActionParametersError } from "./action-parameters";

describe("getActionParametersError for an HTTP action", () => {
  it.each([
    {
      parameters: { priority: "mid" },
      error: '"priority" must be one of low, high',
    },
    { parameters: { priority: "low" }, error: null },
    { parameters: { title: 1 }, error: '"title" must be a string value' },
  ])("$parameters: $error", ({ parameters, error }) => {
    expect(getActionParametersError(TAG_ISSUES, parameters)).toBe(error);
  });

  it("refuses a missing required parameter", () => {
    expect(getActionParametersError(REQUEST_DISCOUNT, { note: "x" })).toBe(
      '"deal_id" is required',
    );
  });

  it("refuses a hidden parameter, whose value is fixed", () => {
    expect(
      getActionParametersError(REQUEST_DISCOUNT, { deal_id: 1, source: "x" }),
    ).toBe('"source" is not a parameter of the action');
  });
});
