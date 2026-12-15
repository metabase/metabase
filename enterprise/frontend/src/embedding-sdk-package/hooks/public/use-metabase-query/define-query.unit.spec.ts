import { defineQuery } from "./define-query";

describe("defineQuery", () => {
  it("returns the query definition unchanged", () => {
    const query = {
      entityId: "revenueQuestionEntity",
      columns: { revenue: { type: "column", name: "revenue" } },
    } as const;

    expect(defineQuery(query)).toBe(query);
  });

  it("returns an older app's table query unchanged", () => {
    const query = {
      entityId: "revenueQuestionEntity",
      source: { type: "table", id: 1 },
      limit: 10,
    };

    // @ts-expect-error an app compiled for an older package still passes a table query
    expect(defineQuery(query)).toBe(query);
  });
});
