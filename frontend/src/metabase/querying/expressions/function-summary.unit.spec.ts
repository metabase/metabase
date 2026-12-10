import { createMockDatabase } from "metabase-types/api/mocks";

import { getFirstSentence, getFunctionSummary } from "./function-summary";

const OPTIONS = { database: createMockDatabase(), reportTimezone: "UTC" };

describe("getFunctionSummary", () => {
  it("should give the short copy written for the function", () => {
    expect(getFunctionSummary("lower", OPTIONS)).toBe(
      "Changes text to lower case.",
    );
  });

  it("should give the first sentence of the description as plain text without short copy", () => {
    expect(getFunctionSummary("if", OPTIONS)).toBe("Alias for case().");
  });
});

describe("getFirstSentence", () => {
  it("should not end the sentence at an abbreviation in parentheses", () => {
    expect(
      getFirstSentence(
        "Returns true if a contains b (or c, etc. if specified). More text.",
      ),
    ).toBe("Returns true if a contains b (or c, etc. if specified).");
    expect(
      getFirstSentence(
        'Extracts the domain name (eg. "metabase") from a URL or email',
      ),
    ).toBe('Extracts the domain name (eg. "metabase") from a URL or email');
  });
});
