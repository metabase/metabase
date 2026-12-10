import { getHelpText } from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { getFilteredClauses, getSummary } from "./utils";

function setup({
  filter = "",
  expressionMode = "expression",
}: {
  filter?: string;
  expressionMode?: Lib.ExpressionMode;
} = {}) {
  // Every feature a clause can require, so this exercises name filtering
  // rather than feature gating.
  const sampleDatabase = createSampleDatabase({
    features: [
      "advanced-math-expressions",
      "collate",
      "convert-timezone",
      "datetime-diff",
      "distinct-where",
      "expressions",
      "expressions/date",
      "expressions/datetime",
      "expressions/float",
      "expressions/integer",
      "expressions/text",
      "expressions/today",
      "percentile-aggregations",
      "regex",
      "regex/lookaheads-and-lookbehinds",
      "split-part",
      "standard-deviation-aggregations",
      "window-functions/offset",
    ],
  });
  const database = sampleDatabase;

  const results = getFilteredClauses({
    filter,
    expressionMode,
    database,
  });
  return { results, database };
}

describe("getFilteredClauses", () => {
  it("should return all clauses when no filter is passed", () => {
    const { results } = setup();

    // The array should be sorted
    expect(results.map((group) => group.category)).toEqual(
      ["conversion", "date", "logical", "math", "string"].sort(),
    );

    const dateFunctions = results[1];

    // The array should be sorted
    expect(dateFunctions.clauses.map((clause) => clause.displayName)).toEqual(
      [
        "convertTimezone",
        "datetimeAdd",
        "datetimeDiff",
        "datetimeSubtract",
        "day",
        "dayName",
        "hour",
        "interval",
        "intervalStartingFrom",
        "minute",
        "month",
        "monthName",
        "now",
        "quarter",
        "quarterName",
        "relativeDateTime",
        "second",
        "timeSpan",
        "week",
        "weekday",
        "year",
      ].sort(),
    );
  });

  it("should filter clauses", () => {
    const { results } = setup({
      filter: "no",
    });

    // The array should be sorted
    expect(results.map((group) => group.category)).toEqual(
      ["date", "logical", "string"].sort(),
    );

    // The array should be sorted
    expect(results[0].clauses.map((clause) => clause.name)).toEqual(["now"]);
    expect(results[1].clauses.map((clause) => clause.name)).toEqual([
      "not-in",
      "not-null",
    ]);
    expect(results[2].clauses.map((clause) => clause.name)).toEqual([
      "does-not-contain",
      "not-empty",
    ]);
  });

  it("should filter clauses based on display name", () => {
    const { results } = setup({
      filter: "regexex",
    });

    expect(results.map((group) => group.category)).toEqual(["string"].sort());
    expect(results[0].clauses.map((clause) => clause.name)).toEqual([
      "regex-match-first",
    ]);
  });

  it("should not filter clauses based on display name", () => {
    const { results } = setup({
      filter: "regex-match-first",
    });

    expect(results).toHaveLength(0);
  });

  it("should find case", () => {
    const { results, database } = setup({
      filter: "case",
    });

    // The array should be sorted
    expect(results.map((group) => group.category)).toEqual(["logical"].sort());

    // The array should be sorted
    expect(results[0].clauses[0]).toEqual(getHelpText("case", database));
  });

  it("should list aggregations and non-aggregation functions in a custom aggregation (metabase#62987)", () => {
    const { results } = setup({ expressionMode: "aggregation" });
    const displayNames = results.flatMap((group) =>
      group.clauses.map((clause) => clause.displayName),
    );

    expect(displayNames).toContain("CountIf");
    expect(displayNames).toContain("notEmpty");
  });
});

describe("getSummary", () => {
  it("should return the first paragraph of a description", () => {
    expect(
      getSummary(
        "Rounds a decimal number down.\n\nFor example, `floor(1.99)`.",
      ),
    ).toBe("Rounds a decimal number down.");
  });

  it("should return a description without examples unchanged", () => {
    expect(getSummary("Returns `true` if the column is null.")).toBe(
      "Returns `true` if the column is null.",
    );
  });

  it("should leave out the example of a real clause", () => {
    const database = createSampleDatabase();
    const description = getHelpText("lower", database)?.description ?? "";

    expect(description).toContain("\n\n");
    expect(getSummary(description)).toBe(
      "Returns the string of text in all lower case.",
    );
  });
});
