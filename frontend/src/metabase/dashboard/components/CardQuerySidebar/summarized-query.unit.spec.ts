import { isSummarizedNotebookQuery } from "./summarized-query";

const COUNT = ["count", {}];

describe("isSummarizedNotebookQuery", () => {
  it.each([
    {
      name: "a notebook query that measures something",
      query: {
        stages: [{ "lib/type": "mbql.stage/mbql", aggregation: [COUNT] }],
      },
      expected: true,
    },
    {
      name: "a summary followed by a step that only filters it",
      query: {
        stages: [
          { "lib/type": "mbql.stage/mbql", aggregation: [COUNT] },
          { "lib/type": "mbql.stage/mbql", filters: [[">", {}, 1, 2]] },
        ],
      },
      expected: true,
    },
    {
      name: "a notebook query with only rows",
      query: { stages: [{ "lib/type": "mbql.stage/mbql" }] },
      expected: false,
    },
    {
      name: "a SQL query",
      query: {
        stages: [{ "lib/type": "mbql.stage/native", native: "select 1" }],
      },
      expected: false,
    },
    {
      name: "a legacy notebook query that measures something",
      query: { type: "query", query: { aggregation: [["count"]] } },
      expected: true,
    },
    {
      name: "a legacy SQL query",
      query: { type: "native", native: { query: "select 1" } },
      expected: false,
    },
    { name: "no query", query: null, expected: false },
  ])("is $expected for $name", ({ query, expected }) => {
    expect(isSummarizedNotebookQuery(query)).toBe(expected);
  });
});
