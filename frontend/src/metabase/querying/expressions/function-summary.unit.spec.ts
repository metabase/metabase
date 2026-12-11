import { createMockDatabase } from "metabase-types/api/mocks";

import { getFunctionSummary, getShortSummary } from "./function-summary";

const OPTIONS = { database: createMockDatabase(), reportTimezone: "UTC" };

describe("getFunctionSummary", () => {
  it("should give the first sentence of the description as plain text", () => {
    expect(getFunctionSummary("lower", OPTIONS)).toBe(
      "Returns the string of text in all lower case.",
    );
  });

  it("should not end the sentence at an abbreviation in parentheses", () => {
    expect(getFunctionSummary("contains", OPTIONS)).toBe(
      "Returns true if string1 contains string2 within it (or string3, etc. if specified).",
    );
    expect(getFunctionSummary("domain", OPTIONS)).toBe(
      'Extracts the domain name (eg. "metabase") from a URL or email',
    );
  });
});

describe("getShortSummary", () => {
  it("should give the short copy written for the function", () => {
    expect(getShortSummary("lower", OPTIONS)).toBe(
      "Changes text to lower case.",
    );
  });

  it("should give the first sentence of the description without short copy", () => {
    expect(getShortSummary("sum-where", OPTIONS)).toBe(
      "Sums up the specified column only for rows where the condition is true.",
    );
  });
});
