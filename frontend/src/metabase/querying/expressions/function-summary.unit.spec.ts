import { createMockDatabase } from "metabase-types/api/mocks";

import { getFunctionSummary } from "./function-summary";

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
